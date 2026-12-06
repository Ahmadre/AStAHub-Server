package com.ahmadre.hinata.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Turns on the {@code @Scheduled} jobs: digests, reminders, retention, the event pollers.
 *
 * <p>On unless {@code hinata.scheduling.enabled} is {@code false}. The test suite switches it
 * off (see {@code build.gradle.kts}). Spring keeps each test class's context cached after the
 * class has finished, and with it that context's scheduler, while the class's MongoDB container
 * is already stopped. Its jobs then ran on against a closed port, each waiting 30 seconds for a
 * server, and would reach another class's data if Docker handed that port to a later container
 * (HIN-183). A test that needs a job calls the job's method itself.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "hinata.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
