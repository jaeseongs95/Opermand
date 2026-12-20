package io.github.jaeseongs95.opermand.store.sql;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Explicit bean registration for {@link SqlBuilder}. */
@Configuration(proxyBeanMethods = false)
public class SqlStoreConfiguration {

    @Bean
    public SqlBuilder sqlBuilder(DataSource dataSource) {
        return new SqlBuilder(dataSource);
    }
}
