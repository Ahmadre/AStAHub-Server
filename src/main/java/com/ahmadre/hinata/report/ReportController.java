package com.ahmadre.hinata.report;

import com.ahmadre.hinata.auth.CurrentUser;
import com.ahmadre.hinata.common.ApiException;
import com.ahmadre.hinata.user.User;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Summarized insights, YouTrack-report style: distributions and trends. Every
 * project report requires membership of that project; the cross-project time
 * report covers only what the caller can see (see {@link ReportService}).
 */
@Tag(name = "Reports")
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class ReportController {

	private final ReportService reports;
	private final CurrentUser currentUser;
	private final java.time.Clock clock;

	@GetMapping("/issues-by-state")
	public Map<String, Long> issuesByState(@RequestParam String projectId) {
		return reports.issuesByState(projectId, currentUser.require());
	}

	@GetMapping("/issues-by-assignee")
	public Map<String, Long> issuesByAssignee(@RequestParam String projectId) {
		return reports.issuesByAssignee(projectId, currentUser.require());
	}

	@GetMapping("/issues-by-priority")
	public Map<String, Long> issuesByPriority(@RequestParam String projectId) {
		return reports.issuesByPriority(projectId, currentUser.require());
	}

	@GetMapping("/created-vs-resolved")
	public List<ReportService.TrendPoint> createdVsResolved(@RequestParam String projectId,
			@RequestParam(defaultValue = "30") int days) {
		return reports.createdVsResolved(projectId, days, currentUser.require());
	}

	/**
	 * Everything the report page's overview draws for one project, in one answer (HIN-157): the
	 * three distributions, the trend and the time per activity over one period. One request where
	 * the page made five, each asking the same access question again.
	 *
	 * <p>The period is {@code from} to {@code to}, both inclusive (HP-18), or, from a client that
	 * predates that, the last {@code days} days. {@code days} in the answer is the period's length;
	 * {@code bucket} says whether a trend point stands for a day, a week or a month, each dated by
	 * its first day inside the period. {@code createdAfter} and {@code resolvedAfter} count what
	 * moved after {@code to}, nought for a period that runs to today.
	 */
	public record Overview(String projectId, int days, LocalDate from, LocalDate to, ReportService.Bucket bucket,
			Map<String, Long> byState, Map<String, Long> byPriority, Map<String, Long> byAssignee,
			List<ReportService.TrendPoint> trend, Map<String, Integer> timePerActivity, long createdAfter,
			long resolvedAfter) {
	}

	/** The longest span the overview covers as a number of last days, as it always did. */
	static final int OVERVIEW_MAX_DAYS = ReportService.MAX_TREND_DAYS;

	@GetMapping("/overview")
	public Overview overview(@RequestParam String projectId, @RequestParam(defaultValue = "30") int days,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		User user = currentUser.require();
		if ((from == null) != (to == null)) {
			throw ApiException.badRequest("error.report.invalidPeriod");
		}
		// A client that names only a number of days keeps the day-by-day trend it always had.
		ReportService.Bucket bucket = null;
		if (from == null) {
			to = LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC));
			from = to.minusDays(Math.clamp(days, 1, OVERVIEW_MAX_DAYS) - 1L);
			bucket = ReportService.Bucket.DAY;
		}
		ReportService.OverviewParts parts = reports.overview(projectId, from, to, bucket, user);
		int span = (int) java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
		return new Overview(projectId, span, from, to, parts.bucket(), parts.byState(), parts.byPriority(),
				parts.byAssignee(), parts.trend(), parts.timePerActivity(), parts.createdAfter(),
				parts.resolvedAfter());
	}

	@GetMapping("/time-per-project")
	public Map<String, Integer> timePerProject(
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return reports.timePerProject(from, to, currentUser.require());
	}

	@GetMapping("/time-per-activity")
	public Map<String, Integer> timePerActivity(@RequestParam String projectId,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return reports.timePerActivity(projectId, from, to, currentUser.require());
	}
}
