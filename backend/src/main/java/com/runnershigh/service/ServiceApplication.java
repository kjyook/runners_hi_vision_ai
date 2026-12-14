package com.runnershigh.service;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import java.time.Clock;
@SpringBootApplication
public class ServiceApplication {
    public static void main(String[] args) { SpringApplication.run(ServiceApplication.class, args); }
    @Bean Clock applicationClock() { return Clock.systemUTC(); }
}
