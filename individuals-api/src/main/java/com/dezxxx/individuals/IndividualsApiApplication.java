package com.dezxxx.individuals;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import reactor.core.publisher.Hooks;

@SpringBootApplication
public class IndividualsApiApplication {

    public static void main(String[] args) {
        // without this, logs and error bodies lose the traceId
        Hooks.enableAutomaticContextPropagation();
        SpringApplication.run(IndividualsApiApplication.class, args);
    }
}
