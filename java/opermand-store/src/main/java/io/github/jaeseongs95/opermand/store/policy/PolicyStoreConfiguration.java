package io.github.jaeseongs95.opermand.store.policy;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.jdbc.core.JdbcOperations;

/** Explicit bean registrations for command policy storage adapters. */
@Configuration(proxyBeanMethods = false)
public class PolicyStoreConfiguration {

    @Bean
    PolicyMapper policyMapper() {
        return new PolicyMapper();
    }

    @Bean
    public JdbcCommandPolicyStore jdbcCommandPolicyStore(
        CommandPolicyRowRepository policies,
        PolicyRuleRowRepository rules,
        PolicyNameRowRepository names,
        JdbcAggregateOperations aggregates,
        PolicyMapper mapper,
        JdbcOperations jdbcOperations
    ) {
        return new JdbcCommandPolicyStore(policies, rules, names, aggregates, mapper, jdbcOperations);
    }
}
