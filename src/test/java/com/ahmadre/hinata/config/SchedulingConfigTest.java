package com.ahmadre.hinata.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.AbstractEnvironment;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scheduled jobs run unless switched off. Only the test suite switches them off (HIN-183): a
 * server that loses them silently stops sending digests and reminders and stops cleaning up.
 */
class SchedulingConfigTest {

	private static final String PROCESSOR = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME;

	/** No system properties and no environment variables: what a server sees without the setting. */
	private final ApplicationContextRunner bare = new ApplicationContextRunner(() -> {
		AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
		context.setEnvironment(new AbstractEnvironment() {
		});
		return context;
	}).withUserConfiguration(SchedulingConfig.class);

	@Test
	void aServerWithoutTheSettingRunsItsJobs() {
		bare.run(context -> assertThat(context).hasBean(PROCESSOR));
	}

	@Test
	void switchedOnItRunsThem() {
		bare.withPropertyValues("hinata.scheduling.enabled=true")
				.run(context -> assertThat(context).hasBean(PROCESSOR));
	}

	@Test
	void switchedOffNothingIsScheduled() {
		bare.withPropertyValues("hinata.scheduling.enabled=false")
				.run(context -> assertThat(context).doesNotHaveBean(PROCESSOR));
	}
}
