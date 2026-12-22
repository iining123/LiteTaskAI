package com.litetask.common.web.config;

import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.filter.TraceIdFilter;
import com.litetask.common.web.filter.RequestLogFilter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;

@Configuration
@Import({ GlobalExceptionHandler.class, ApiResponseAdvice.class })
@EnableConfigurationProperties(LoggingProperties.class)
/**
 * Spring Boot auto-configuration for the common web infrastructure shared by every LiteTask
 * microservice.
 * <p>
 * Imports the global {@link GlobalExceptionHandler} and {@link ApiResponseAdvice}, enables the
 * {@link LoggingProperties} configuration properties, and registers the request filters with
 * deliberate ordering:
 * <ul>
 *   <li>{@link TraceIdFilter} runs first ({@link Ordered#HIGHEST_PRECEDENCE}) so a trace id is
 *       established before any other filter or request handling runs;</li>
 *   <li>{@link RequestLogFilter} runs one precedence step later so the trace id is already in the
 *       MDC when its log lines are written, and is {@link FilterRegistrationBean#setEnabled(boolean)
 *       disabled} when {@link LoggingProperties#isRequestLogEnabled()} is {@code false}.</li>
 * </ul>
 */
public class CommonWebAutoConfiguration {

    /**
     * Registers the {@link TraceIdFilter} for all paths at {@link Ordered#HIGHEST_PRECEDENCE} so it
     * establishes the trace id before any other filter runs.
     */
    @Bean
    public FilterRegistrationBean<TraceIdFilter> traceIdFilterRegistration() {
        FilterRegistrationBean<TraceIdFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new TraceIdFilter());
        registration.addUrlPatterns("/*");
        registration.setName("traceIdFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /**
     * Registers the {@link RequestLogFilter} for all paths, one precedence step after the trace id
     * filter, configured from {@link LoggingProperties} and enabled only when request logging is
     * turned on.
     */
    @Bean
    public FilterRegistrationBean<RequestLogFilter> requestLogFilterRegistration(LoggingProperties properties) {
        FilterRegistrationBean<RequestLogFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new RequestLogFilter(properties));
        registration.addUrlPatterns("/*");
        registration.setName("requestLogFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        registration.setEnabled(properties.isRequestLogEnabled());
        return registration;
    }
}
