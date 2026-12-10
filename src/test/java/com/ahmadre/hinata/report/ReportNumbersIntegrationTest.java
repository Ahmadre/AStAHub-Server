package com.ahmadre.hinata.report;

import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.issue.Issue;
import com.ahmadre.hinata.issue.IssueRepository;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.timetracking.WorkItem;
import com.ahmadre.hinata.timetracking.WorkItemRepository;
import com.ahmadre.hinata.user.Role;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The numbers {@link ReportService} answers with, and the bounds it answers
 * within. Who may ask is pinned next door, in
 * {@code timetracking.TimeTrackingAccessIntegrationTest}.
 *
 * <p>Every report here was rewritten to let Mongo do the counting, or to read
 * back only the field being counted. The point of this class is that none of
 * the answers moved when the arithmetic did.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class ReportNumbersIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired
	private MongoTemplate mongo;
	@Autowired
	private ReportService reports;
	@Autowired
	private IssueRepository issues;
	@Autowired
	private ProjectRepository projects;
	@Autowired
	private WorkItemRepository workItems;
	@Autowired
	private UserRepository users;

	private User admin;
	private Project project;

	private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

	@BeforeEach
	void seed() {
		for (String collection : List.of("issues", "projects", "teams", "users", "work_items")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		admin = users.save(User.builder().email("admin@example.org").username("admin")
				.displayName("admin").roles(Set.of(Role.ADMIN)).active(true).build());
		project = projects.save(Project.builder().key("HIN").name("Hinata")
				.leadId(admin.getId()).leadIds(new ArrayList<>(List.of(admin.getId())))
				.memberIds(new ArrayList<>(List.of(admin.getId()))).build());
	}

	private Issue issue(int number, String state, Issue.Priority priority, String assigneeId,
			Instant createdAt, Instant resolvedAt) {
		Issue saved = issues.save(Issue.builder().projectId(project.getId())
				.readableId("HIN-" + number).numberInProject(number).title("Issue " + number)
				.state(state).priority(priority).assigneeId(assigneeId).spentMinutes(0)
				.watcherIds(new ArrayList<>()).assigneeIds(new ArrayList<>())
				.tags(new ArrayList<>()).dependsOnIds(new ArrayList<>()).build());
		// createdAt is written by auditing, resolvedAt only on a real transition —
		// both are set here directly so the trend has something to bucket. Through
		// the template, so the String id is converted to the ObjectId it is stored
		// as; a raw filter on the String matches nothing and says so with silence.
		Update stamps = new Update().set("createdAt", createdAt);
		if (resolvedAt != null) {
			stamps.set("resolvedAt", resolvedAt);
		}
		mongo.updateFirst(Query.query(Criteria.where("_id").is(saved.getId())), stamps, Issue.class);
		return saved;
	}

	private void log(int minutes, LocalDate day) {
		workItems.save(WorkItem.builder().projectId(project.getId()).userId(admin.getId())
				.date(day).durationMinutes(minutes).activityType("Development").build());
	}

	// --- distributions ---------------------------------------------------------

	@Test
	void theDistributionsCountEveryIssueOnTheFieldTheyName() {
		Instant now = Instant.now();
		issue(1, "Open", Issue.Priority.MAJOR, admin.getId(), now, null);
		issue(2, "Open", Issue.Priority.MINOR, null, now, null);
		issue(3, "Done", Issue.Priority.MAJOR, admin.getId(), now, now);

		assertThat(reports.issuesByState(project.getId(), admin))
				.containsOnly(org.assertj.core.api.Assertions.entry("Open", 2L),
						org.assertj.core.api.Assertions.entry("Done", 1L));
		assertThat(reports.issuesByPriority(project.getId(), admin))
				.containsOnly(org.assertj.core.api.Assertions.entry("MAJOR", 2L),
						org.assertj.core.api.Assertions.entry("MINOR", 1L));
		assertThat(reports.issuesByAssignee(project.getId(), admin))
				.as("an issue nobody owns counts under a name, not under null")
				.containsOnly(org.assertj.core.api.Assertions.entry(admin.getId(), 2L),
						org.assertj.core.api.Assertions.entry("unassigned", 1L));
	}

	// --- the trend --------------------------------------------------------------

	@Test
	void theTrendBucketsEachIssueOnceOntoItsOwnDay() {
		Instant twoDaysAgo = TODAY.minusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant()
				.plus(9, ChronoUnit.HOURS);
		Instant yesterday = TODAY.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
				.plus(9, ChronoUnit.HOURS);
		issue(1, "Done", Issue.Priority.MAJOR, null, twoDaysAgo, yesterday);
		issue(2, "Open", Issue.Priority.MAJOR, null, twoDaysAgo, null);
		// Outside the window: counted by neither column.
		issue(3, "Open", Issue.Priority.MAJOR, null,
				TODAY.minusDays(40).atStartOfDay(ZoneOffset.UTC).toInstant(), null);

		List<ReportService.TrendPoint> trend = reports.createdVsResolved(project.getId(), 7, admin);

		assertThat(trend).hasSize(7);
		assertThat(trend.getFirst().date()).isEqualTo(TODAY.minusDays(6));
		assertThat(trend.getLast().date()).isEqualTo(TODAY);
		assertThat(trend).anySatisfy(point -> {
			assertThat(point.date()).isEqualTo(TODAY.minusDays(2));
			assertThat(point.created()).isEqualTo(2);
			assertThat(point.resolved()).isZero();
		});
		assertThat(trend).anySatisfy(point -> {
			assertThat(point.date()).isEqualTo(TODAY.minusDays(1));
			assertThat(point.created()).isZero();
			assertThat(point.resolved()).isEqualTo(1);
		});
		assertThat(trend.stream().mapToLong(ReportService.TrendPoint::created).sum())
				.as("the issue from six weeks ago is outside the window").isEqualTo(2);
	}

	@Test
	void theTrendWindowIsCappedRatherThanTrusted() {
		assertThat(reports.createdVsResolved(project.getId(), 10_000, admin))
				.hasSize(ReportService.MAX_TREND_DAYS);
		assertThat(reports.createdVsResolved(project.getId(), 0, admin)).hasSize(1);
	}

	// --- the overview over a chosen period (HP-18) -------------------------------

	private static Instant at(LocalDate day) {
		return day.atStartOfDay(ZoneOffset.UTC).toInstant().plus(9, ChronoUnit.HOURS);
	}

	@Test
	void anOverviewOfAPastMonthCountsThatMonthDayByDayAndWhatMovedAfterIt() {
		LocalDate march = LocalDate.of(2025, 3, 1);
		issue(1, "Done", Issue.Priority.MAJOR, null, at(march.plusDays(2)), at(march.plusDays(9)));
		// Created in the month, resolved after it: open on its last day.
		issue(2, "Done", Issue.Priority.MAJOR, null, at(march.plusDays(4)), at(LocalDate.of(2025, 5, 1)));
		// Created before the month and resolved in it: only the resolution counts.
		issue(3, "Done", Issue.Priority.MAJOR, null, at(LocalDate.of(2025, 1, 10)), at(march.plusDays(20)));
		// Created after it, still open.
		issue(4, "Open", Issue.Priority.MAJOR, null, at(LocalDate.of(2025, 6, 1)), null);
		log(30, march.plusDays(3));
		log(60, LocalDate.of(2025, 4, 1));

		ReportService.OverviewParts parts = reports.overview(project.getId(), march, LocalDate.of(2025, 3, 31),
				admin);

		assertThat(parts.bucket()).isEqualTo(ReportService.Bucket.DAY);
		assertThat(parts.trend()).hasSize(31);
		assertThat(parts.trend().getFirst().date()).isEqualTo(march);
		assertThat(parts.trend().stream().mapToLong(ReportService.TrendPoint::created).sum()).isEqualTo(2);
		assertThat(parts.trend().stream().mapToLong(ReportService.TrendPoint::resolved).sum()).isEqualTo(2);
		assertThat(parts.timePerActivity()).containsExactly(org.assertj.core.api.Assertions.entry("Development", 30));
		assertThat(parts.createdAfter()).as("issue 4").isEqualTo(1);
		assertThat(parts.resolvedAfter()).as("issue 2").isEqualTo(1);
		assertThat(parts.byState()).as("the distributions stand as they are today")
				.containsOnly(org.assertj.core.api.Assertions.entry("Done", 3L),
						org.assertj.core.api.Assertions.entry("Open", 1L));
	}

	@Test
	void aLongerPeriodIsCountedByTheWeekAndLongerStillByTheMonth() {
		// 2025-01-01 is a Wednesday: the first week starts on the period's own first day.
		LocalDate from = LocalDate.of(2025, 1, 1);
		issue(1, "Open", Issue.Priority.MAJOR, null, at(LocalDate.of(2025, 1, 8)), null);
		issue(2, "Open", Issue.Priority.MAJOR, null, at(LocalDate.of(2025, 1, 12)), null);

		ReportService.OverviewParts year = reports.overview(project.getId(), from, LocalDate.of(2025, 12, 31),
				admin);
		assertThat(year.bucket()).isEqualTo(ReportService.Bucket.WEEK);
		assertThat(year.trend().get(0).date()).isEqualTo(from);
		assertThat(year.trend().get(1).date()).isEqualTo(LocalDate.of(2025, 1, 6));
		assertThat(year.trend().get(1).created()).as("Wednesday and Sunday of one week").isEqualTo(2);
		assertThat(year.trend().getLast().date()).isEqualTo(LocalDate.of(2025, 12, 29));

		ReportService.OverviewParts decade = reports.overview(project.getId(), LocalDate.of(2016, 1, 1),
				LocalDate.of(2025, 12, 31), admin);
		assertThat(decade.bucket()).isEqualTo(ReportService.Bucket.MONTH);
		assertThat(decade.trend()).hasSize(120);
		// A year that ends on a Wednesday: its last week runs past it, and a resolution on the Friday
		// after belongs to the next period, not to this one.
		issue(3, "Done", Issue.Priority.MAJOR, null, at(LocalDate.of(2025, 12, 30)), at(LocalDate.of(2026, 1, 2)));
		ReportService.OverviewParts toWednesday = reports.overview(project.getId(), LocalDate.of(2025, 1, 2),
				LocalDate.of(2025, 12, 31), admin);
		assertThat(toWednesday.trend().stream().mapToLong(ReportService.TrendPoint::resolved).sum()).isZero();
		assertThat(toWednesday.trend().getLast().created()).isEqualTo(1);
		assertThat(decade.trend()).anySatisfy(point -> {
			assertThat(point.date()).isEqualTo(from);
			assertThat(point.created()).isEqualTo(2);
		});
	}

	@Test
	void anOverviewPeriodMustBeInOrderNotInTheFutureAndNotEndless() {
		assertThatThrownBy(() -> reports.overview(project.getId(), TODAY, TODAY.minusDays(1), admin))
				.isInstanceOf(ApiException.class).hasMessageContaining("error.report.invalidPeriod");
		assertThatThrownBy(() -> reports.overview(project.getId(), TODAY.plusDays(2), TODAY.plusDays(3), admin))
				.isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> reports.overview(project.getId(),
				TODAY.minusDays(ReportService.MAX_OVERVIEW_DAYS), TODAY, admin))
				.isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> reports.overview(project.getId(), TODAY, TODAY.plusDays(2), admin))
				.as("an end in the future").isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> reports.overview(project.getId(), LocalDate.of(-300_000_000, 1, 1),
				LocalDate.of(-300_000_000, 1, 2), admin))
				.as("a start further back than any period reaches").isInstanceOf(ApiException.class);

		assertThat(reports.overview(project.getId(), TODAY.minusDays(ReportService.MAX_OVERVIEW_DAYS - 1L),
				TODAY, admin).bucket()).as("thirty years is still allowed").isEqualTo(ReportService.Bucket.MONTH);
		assertThat(reports.overview(project.getId(), TODAY, TODAY, admin).trend())
				.as("a single day is a period of one").hasSize(1);
	}

	// --- time per project -------------------------------------------------------

	@Test
	void timePerProjectSumsTheWindowAndNothingElse() {
		log(30, TODAY);
		log(45, TODAY.minusDays(1));
		log(60, TODAY.minusDays(10));

		assertThat(reports.timePerProject(TODAY.minusDays(2), TODAY, admin))
				.containsExactly(org.assertj.core.api.Assertions.entry(project.getId(), 75));
	}

	/**
	 * Without a bound, one request could ask for every year at once — the whole
	 * collection, in memory, to produce one number per project.
	 */
	@Test
	void aTimeReportRefusesAWindowWiderThanAYear() {
		assertThatThrownBy(() -> reports.timePerProject(
				TODAY.minusDays(ReportService.MAX_TIME_RANGE_DAYS + 1), TODAY, admin))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.report.invalidRange");
		assertThatThrownBy(() -> reports.timePerActivity(project.getId(),
				TODAY.minusDays(ReportService.MAX_TIME_RANGE_DAYS + 1), TODAY, admin))
				.isInstanceOf(ApiException.class)
				.hasMessageContaining("error.report.invalidRange");
		assertThatThrownBy(() -> reports.timePerProject(TODAY, TODAY.minusDays(1), admin))
				.isInstanceOf(ApiException.class);

		assertThat(reports.timePerProject(TODAY.minusDays(ReportService.MAX_TIME_RANGE_DAYS),
				TODAY, admin)).as("a year is still allowed").isEmpty();
	}
}
