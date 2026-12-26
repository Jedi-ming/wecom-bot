package io.github.jediming.wecombot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class WecomBotApplication {
    public static void main(String[] args) {
        SpringApplication.run(WecomBotApplication.class, args);
    }
}
