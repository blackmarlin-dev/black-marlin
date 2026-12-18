package dev.blackmarlin.bench.data.jpa;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.blackmarlin.bench.data.Database;
import jakarta.persistence.EntityManagerFactory;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Spring Data JPA as a Spring Boot app configures it (HikariCP, Hibernate, JPA transactions),
 * without Boot's startup. Insert batching is turned on, which Boot leaves off, so batch inserts
 * aren't one statement per row.
 */
@Configuration
@EnableTransactionManagement
@EnableJpaRepositories(basePackageClasses = JpaOrders.class)
public class JpaConfig {

    @Bean(destroyMethod = "close")
    public HikariDataSource dataSource() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(Database.URL);
        config.setUsername(Database.USER);
        config.setPassword(Database.PASSWORD);
        config.setMaximumPoolSize(Database.POOL_SIZE);
        return new HikariDataSource(config);
    }

    @Bean
    public LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
        LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(dataSource);
        factory.setPackagesToScan(JpaOrder.class.getPackageName());
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of(
            "hibernate.hbm2ddl.auto", "none",
            "hibernate.jdbc.batch_size", "1000",
            "hibernate.order_inserts", "true",
            "hibernate.order_updates", "true",
            // BENCH_SHOW_SQL=1 prints Hibernate's SQL, to check what a benchmark runs.
            "hibernate.show_sql", String.valueOf(System.getenv("BENCH_SHOW_SQL") != null)));
        return factory;
    }

    @Bean
    public PlatformTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        return new JpaTransactionManager(entityManagerFactory);
    }

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }
}
