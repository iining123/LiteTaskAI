package com.litetask.common.db.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.litetask.common.db.handler.UuidTypeHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

/**
 * MyBatis-Plus persistence configuration.
 *
 * <p>Installs the {@link PaginationInnerInterceptor} tuned for {@link DbType#POSTGRE_SQL} so paged
 * queries are rewritten to Postgres-compatible SQL, and registers {@link UuidTypeHandler} for
 * {@link UUID} parameters/result columns so MyBatis can bind them against the Postgres {@code uuid}
 * column type instead of failing with a null type handler (see {@link UuidTypeHandler}).
 */
@Configuration
public class MybatisPlusConfig {

    /**
     * The MyBatis-Plus interceptor chain, configured with the {@link PaginationInnerInterceptor} for
     * {@link DbType#POSTGRE_SQL}.
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));
        return interceptor;
    }

    /**
     * Register a {@link UUID} type handler so MyBatis can bind UUID parameters/rows against the
     * Postgres {@code uuid} column type (see {@link UuidTypeHandler}).
     */
    @Bean
    public ConfigurationCustomizer uuidTypeHandlerCustomizer() {
        return configuration -> configuration.getTypeHandlerRegistry()
                .register(UUID.class, new UuidTypeHandler());
    }
}

