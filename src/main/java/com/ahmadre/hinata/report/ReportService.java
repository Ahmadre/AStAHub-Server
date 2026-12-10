package com.ahmadre.hinata.report;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectService;
import com.ahmadre.hinata.timetracking.WorkItem;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The numbers behind {@link ReportController}, each scoped by the caller: a
 * project report is for the project's members, and the cross-project time
 * report only ever sums projects the caller can see. The shapes are unchanged
 * from 1.x — the docs promise exactly these maps.
 *
 * <p>Tested in two places: {@code report.ReportNumbersIntegrationTest} for the
 * numbers and the windows they are counted over, and
 * {@code timetracking.TimeTrackingAccessIntegrationTest} for who may ask —
 * which lives there because it shares that class's fixture of members,
 * outsiders and two projects.
 */
@Service
@RequiredArgsConstructor
public class ReportService {

	/** Longest created-vs-resolved window, in days. */
	static final int MAX_TREND_DAYS = 180;
	/** Longest window a time report may cover, in days — a year and a day for leap years. */
	static final int MAX_TIME_RANGE_DAYS = 366;

	private static final String DEFAULT_ACTIVITY = "Development";

	private final MongoTemplate mongo;
	private final ProjectService projects;
	private final Clock clock;

	public record TrendPoint(LocalDate date, long created, long resolved) {
	}

	/**
	 * How finely the overview's trend is counted (HP-18). A span of a few months reads day by day; a
	 * year or two by the week, and anything longer by the month, so a trend over a decade is a hundred
	 * and twenty points rather than three and a half thousand.
	 */
	public enum Bucket {
		DAY, WEEK, MONTH;

		/** The bucket a span of {@code days} days is counted in. */
		static Bucket forSpan(long days) {
			if (days <= DAY_BUCKET_MAX_DAYS) {
				return DAY;
			}
			return days <= WEEK_BUCKET_MAX_DAYS ? WEEK : MONTH;
		}

		/** The first day of the bucket {@code day} falls in, never before {@code from}. */
		LocalDate startOf(LocalDate day, LocalDate from) {
			LocalDate start = switch (this) {
				case DAY -> day;
				case WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
				case MONTH -> day.withDayOfMonth(1);
			};
			return start.isBefore(from) ? from : start;
		}

		/** The first day of the bucket after the one starting on {@code start}. */
		LocalDate next(LocalDate start) {
			return switch (this) {
				case DAY -> start.plusDays(1);
				case WEEK -> start.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
				case MONTH -> start.withDayOfMonth(1).plusMonths(1);
			};
		}
	}

	/** Longest span counted day by day: a quarter, with a day to spare for the longest one. */
	static final int DAY_BUCKET_MAX_DAYS = 92;
	/** Longest span counted week by week: two years, a leap day included. */
	static final int WEEK_BUCKET_MAX_DAYS = 731;
	/** Longest span the overview covers (HP-18): thirty years, leap days included. */
	static final int MAX_OVERVIEW_DAYS = 30 * 366;

	/**
	 * The overview's figures of one project (HIN-157), asked of the access check once rather than
	 * once per figure: the distributions as they stand, and from [from] to [to] the trend, counted in
	 * [bucket]s, and the time per activity. [createdAfter] and [resolvedAfter] count what moved after
	 * [to], so a reader can work out how many issues were open on the period's last day from how many
	 * are open now.
	 */
	public record OverviewParts(Map<String, Long> byState, Map<String, Long> byPriority,
			Map<String, Long> byAssignee, Bucket bucket, List<TrendPoint> trend,
			Map<String, Integer> timePerActivity, long createdAfter, long resolvedAfter) {
	}

	/**
	 * The overview of one project from {@code from} to {@code to}, both inclusive, both UTC days,
	 * its trend counted in the bucket the span calls for. Neither end may be later than tomorrow, the
	 * furthest any time zone is ahead of UTC, nor earlier than the longest span reaches back from
	 * today, and the span may not run longer than {@link #MAX_OVERVIEW_DAYS}.
	 */
	public OverviewParts overview(String projectId, LocalDate from, LocalDate to, User user) {
		return overview(projectId, from, to, null, user);
	}

	/** {@link #overview(String, LocalDate, LocalDate, User)} with the trend in {@code bucket}, if given. */
	public OverviewParts overview(String projectId, LocalDate from, LocalDate to, Bucket bucket, User user) {
		requireMember(projectId, user);
		LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
		if (from.isAfter(to) || to.isAfter(today.plusDays(1))
				|| from.isBefore(today.minusDays(MAX_OVERVIEW_DAYS))
				|| ChronoUnit.DAYS.between(from, to) >= MAX_OVERVIEW_DAYS) {
			throw ApiException.badRequest("error.report.invalidPeriod");
		}
		if (bucket == null) {
			bucket = Bucket.forSpan(ChronoUnit.DAYS.between(from, to) + 1);
		}
		Date after = Date.from(to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
		boolean past = to.isBefore(today);
		return new OverviewParts(countBy(projectId, "state", null), countBy(projectId, "priority", null),
				countBy(projectId, "assigneeId", UNASSIGNED), bucket, trend(projectId, from, to, bucket),
				activityMinutes(projectId, from, to),
				past ? countSince(projectId, "createdAt", after) : 0,
				past ? countSince(projectId, "resolvedAt", after) : 0);
	}

	/** How many of the project's issues carry {@code field} at or after {@code since}. */
	private long countSince(String projectId, String field, Date since) {
		return mongo.count(Query.query(Criteria.where("projectId").is(projectId).and(field).gte(since)),
				"issues");
	}

	/** The key an issue without an assignee is counted under. */
	public static final String UNASSIGNED = "unassigned";

	public Map<String, Long> issuesByState(String projectId, User user) {
		requireMember(projectId, user);
		return countBy(projectId, "state", null);
	}

	public Map<String, Long> issuesByAssignee(String projectId, User user) {
		requireMember(projectId, user);
		return countBy(projectId, "assigneeId", UNASSIGNED);
	}

	public Map<String, Long> issuesByPriority(String projectId, User user) {
		requireMember(projectId, user);
		return countBy(projectId, "priority", null);
	}

	/**
	 * How many issues were opened and closed on each of the last {@code days}
	 * days.
	 *
	 * <p>Counted in one pass over two timestamps. The obvious reading — walk the
	 * days, and for each one count the issues that match — costs days × issues,
	 * which on a ten-thousand-issue project at the full window is three and a
	 * half million date conversions to produce a hundred and eighty numbers.
	 * Bucketing instead visits each issue once.
	 */
	public List<TrendPoint> createdVsResolved(String projectId, int days, User user) {
		requireMember(projectId, user);
		return trend(projectId, days);
	}

	private List<TrendPoint> trend(String projectId, int days) {
		int range = Math.clamp(days, 1, MAX_TREND_DAYS);
		LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
		return trend(projectId, today.minusDays(range - 1L), today, Bucket.DAY);
	}

	/**
	 * Created and resolved per {@code bucket} from {@code from} to {@code to}, each point dated by
	 * the first day of its bucket (the first one by {@code from} itself, which may fall mid-week or
	 * mid-month).
	 */
	private List<TrendPoint> trend(String projectId, LocalDate from, LocalDate to, Bucket bucket) {
		Map<LocalDate, long[]> perBucket = new LinkedHashMap<>();
		for (LocalDate start = from; !start.isAfter(to); start = bucket.next(start)) {
			perBucket.put(start, new long[2]);
		}
		// Only the two timestamps are read, and read as raw documents: an issue
		// carries its whole rich-text description, none of which a count needs,
		// and a partial issue cannot be mapped back onto the entity anyway (its
		// constructor takes primitives, which a missing field has no value for).
		// Only issues that moved inside the window count; the rest are not read at all.
		Date since = Date.from(from.atStartOfDay(ZoneOffset.UTC).toInstant());
		Date until = Date.from(to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
		Query query = Query.query(Criteria.where("projectId").is(projectId).orOperator(
				Criteria.where("createdAt").gte(since).lt(until),
				Criteria.where("resolvedAt").gte(since).lt(until)));
		query.fields().include("createdAt").include("resolvedAt");
		// Streamed, not listed: over thirty years that may be every issue of the project.
		try (var issues = mongo.stream(query, Document.class, "issues")) {
			issues.forEach(issue -> {
				bump(perBucket, bucket, from, to, issue.get("createdAt", Date.class), 0);
				bump(perBucket, bucket, from, to, issue.get("resolvedAt", Date.class), 1);
			});
		}
		List<TrendPoint> points = new ArrayList<>(perBucket.size());
		perBucket.forEach((day, counts) -> points.add(new TrendPoint(day, counts[0], counts[1])));
		return points;
	}

	/**
	 * Counts {@code stamp} in its bucket, when it falls from {@code from} to {@code to}: an issue read
	 * for its creation inside the window may have been resolved after it (in a week or month the
	 * window ends in the middle of), or the other way round, and that other stamp belongs to no
	 * bucket here.
	 */
	private static void bump(Map<LocalDate, long[]> perBucket, Bucket bucket, LocalDate from, LocalDate to,
			Date stamp, int slot) {
		if (stamp == null) {
			return;
		}
		LocalDate day = LocalDate.ofInstant(stamp.toInstant(), ZoneOffset.UTC);
		if (day.isBefore(from) || day.isAfter(to)) {
			return;
		}
		long[] counts = perBucket.get(bucket.startOf(day, from));
		if (counts != null) {
			counts[slot]++;
		}
	}

	/**
	 * Minutes per project in the range — over the projects {@code user} can see.
	 * Entries without a project (detached from a deleted issue in a project that
	 * has since gone) are skipped: a null key would have no name
	 * to show and no JSON to serialize to.
	 *
	 * <p>Mongo does the summing. Reading the entries to add them up here meant an
	 * admin could ask for every year at once and pull the whole collection into
	 * memory to produce one number per project; the window is now bounded like
	 * every other one, and what comes back is one row per project either way.
	 */
	public Map<String, Integer> timePerProject(LocalDate from, LocalDate to, User user) {
		requireRange(from, to);
		Criteria criteria = Criteria.where("date").gte(from).lte(to);
		List<String> visible = projects.visibleTo(user).stream().map(Project::getId).toList();
		if (visible.isEmpty()) {
			return new LinkedHashMap<>();
		}
		criteria = criteria.and("projectId").in(visible);
		Map<String, Integer> result = new LinkedHashMap<>();
		Aggregation aggregation = Aggregation.newAggregation(
				Aggregation.match(criteria),
				Aggregation.group("projectId").sum("durationMinutes").as("minutes"));
		for (Document row : mongo.aggregate(aggregation, WorkItem.class, Document.class)) {
			Object projectId = row.get("_id");
			if (projectId != null && row.get("minutes") instanceof Number minutes) {
				result.put(projectId.toString(), minutes.intValue());
			}
		}
		return result;
	}

	/**
	 * Minutes per activity in one project. Summed in the query for the same
	 * reason as {@link #timePerProject}: a busy project over the permitted year
	 * is tens of thousands of entries, and the answer is about six numbers.
	 */
	public Map<String, Integer> timePerActivity(String projectId, LocalDate from, LocalDate to,
			User user) {
		requireMember(projectId, user);
		requireRange(from, to);
		return activityMinutes(projectId, from, to);
	}

	private Map<String, Integer> activityMinutes(String projectId, LocalDate from, LocalDate to) {
		Aggregation aggregation = Aggregation.newAggregation(
				Aggregation.match(Criteria.where("projectId").is(projectId)
						.and("date").gte(from).lte(to)),
				Aggregation.group("activityType").sum("durationMinutes").as("minutes"));
		Map<String, Integer> result = new LinkedHashMap<>();
		for (Document row : mongo.aggregate(aggregation, WorkItem.class, Document.class)) {
			if (row.get("minutes") instanceof Number minutes) {
				// Nothing is dropped: an entry without an activity counts under
				// the default, which is what one written before 2.0 reads as.
				// Capped rather than wrapped: thirty years of a busy project may pass what an int holds.
				Object activity = row.get("_id");
				result.merge(activity != null ? activity.toString() : DEFAULT_ACTIVITY,
						(int) Math.min(Integer.MAX_VALUE, minutes.longValue()),
						(a, b) -> (int) Math.min(Integer.MAX_VALUE, (long) a + b));
			}
		}
		return result;
	}

	/** 404 for a project that does not exist, 403 for one the caller is not a member of. */
	private void requireMember(String projectId, User user) {
		projects.assertMember(projects.get(projectId), user);
	}

	/** The same guard the timesheet applies, at the width a report is allowed. */
	private static void requireRange(LocalDate from, LocalDate to) {
		if (from.isAfter(to) || ChronoUnit.DAYS.between(from, to) > MAX_TIME_RANGE_DAYS) {
			throw ApiException.badRequest("error.report.invalidRange");
		}
	}

	/**
	 * A distribution over one field of a project's issues, counted from that
	 * field alone: an issue document is mostly its rich-text description, and no
	 * count needs a word of it.
	 *
	 * <p>An issue that carries no value there counts under {@code absent}, and
	 * where there is no sensible name for that — a state, a priority; every
	 * issue has both — it is left out rather than counted under a null key,
	 * which has nothing to show and no JSON to serialize to.
	 */
	private Map<String, Long> countBy(String projectId, String field, String absent) {
		Query query = Query.query(Criteria.where("projectId").is(projectId));
		query.fields().include(field);
		Map<String, Long> result = new LinkedHashMap<>();
		for (Document issue : mongo.find(query, Document.class, "issues")) {
			Object value = issue.get(field);
			String key = value != null ? value.toString() : absent;
			if (key != null) {
				result.merge(key, 1L, Long::sum);
			}
		}
		return result;
	}
}
