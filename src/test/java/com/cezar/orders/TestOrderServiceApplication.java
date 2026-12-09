package com.cezar.orders;

import com.cezar.orders.support.Containers;
import org.springframework.boot.SpringApplication;

/** Runs the demo from the IDE with throwaway containers: {@code ./mvnw spring-boot:test-run}. */
class TestOrderServiceApplication {

    public static void main(String[] args) {
        SpringApplication.from(OrderServiceApplication::main)
                .with(Containers.class)
                .withAdditionalProfiles("demo")
                .run(args);
    }
}
