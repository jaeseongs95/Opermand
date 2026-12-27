package io.github.jaeseongs95.opermand.client.cli;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import tools.jackson.databind.json.JsonMapper;

@SpringBootApplication(proxyBeanMethods = false)
class ClientCliConfiguration {

    @Bean
    Clock clientClock() {
        return Clock.systemUTC();
    }

    @Bean
    ApplicationRunner clientApplicationRunner(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clientClock,
        ObjectProvider<ClientCliRunner.Invocation> invocationProvider
    ) {
        return _ -> {
            ClientCliRunner.Invocation invocation = invocationProvider.getObject();
            try (ClientCommand command = new ClientCommand(environment, jsonMapper, clientClock, invocation.out(), invocation.err(), invocation.in())) {
                int code = command.run(invocation.rawArgs());
                invocation.setExitCode(code);
            }
        };
    }
}
