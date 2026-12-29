package com.mishcon.portal.people;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.mishcon.portal")
@EnableScheduling
public class PeopleApplication {
    public static void main(String[] args) {
        SpringApplication.run(PeopleApplication.class, args);
    }

    /** Calendar dates (start dates, leave dates) are days in the firm's time zone. */
    @Bean
    Clock clock(@Value("${portal.time-zone:Europe/London}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }
}
