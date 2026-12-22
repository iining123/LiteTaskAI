package com.litetask.common.web.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for HTTP request logging, bound from the {@code litetask.logging.*}
 * prefix and consumed by {@link com.litetask.common.web.filter.RequestLogFilter}.
 */
@ConfigurationProperties(prefix = "litetask.logging")
public class LoggingProperties {

    /** Whether HTTP request logging is enabled. */
    private boolean requestLogEnabled = true;
    /** Whether sensitive values in headers, query strings and bodies are masked before logging. */
    private boolean maskSensitiveFields = true;
    /** Whether request and response bodies are captured and included in the request log. */
    private boolean logRequestBody = false;
    /** Maximum number of characters logged from a body; must be greater than 0 for body logging to take effect. */
    private int maxRequestBodyLogLength = 0;
    /** Whether the MDC context (trace id) is propagated to asynchronous tasks so their log lines carry it. */
    private boolean asyncMdcEnabled = true;
    /** Log format used for the request log output (e.g. {@code text} or {@code json}). */
    private String logFormat = "text";

    public boolean isRequestLogEnabled() {
        return requestLogEnabled;
    }

    public void setRequestLogEnabled(boolean requestLogEnabled) {
        this.requestLogEnabled = requestLogEnabled;
    }

    public boolean isMaskSensitiveFields() {
        return maskSensitiveFields;
    }

    public void setMaskSensitiveFields(boolean maskSensitiveFields) {
        this.maskSensitiveFields = maskSensitiveFields;
    }

    public boolean isLogRequestBody() {
        return logRequestBody;
    }

    public void setLogRequestBody(boolean logRequestBody) {
        this.logRequestBody = logRequestBody;
    }

    public int getMaxRequestBodyLogLength() {
        return maxRequestBodyLogLength;
    }

    public void setMaxRequestBodyLogLength(int maxRequestBodyLogLength) {
        this.maxRequestBodyLogLength = maxRequestBodyLogLength;
    }

    public boolean isAsyncMdcEnabled() {
        return asyncMdcEnabled;
    }

    public void setAsyncMdcEnabled(boolean asyncMdcEnabled) {
        this.asyncMdcEnabled = asyncMdcEnabled;
    }

    public String getLogFormat() {
        return logFormat;
    }

    public void setLogFormat(String logFormat) {
        this.logFormat = logFormat;
    }
}
