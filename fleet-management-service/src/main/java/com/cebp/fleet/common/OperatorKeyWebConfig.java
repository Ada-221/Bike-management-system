package com.cebp.fleet.common;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Registers the operator-key check on every route. The check itself does nothing unless a key is configured. */
@Configuration
class OperatorKeyWebConfig implements WebMvcConfigurer {
    private final OperatorKeyInterceptor operatorKey;

    OperatorKeyWebConfig(OperatorKeyInterceptor operatorKey) {
        this.operatorKey = operatorKey;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(operatorKey);
    }
}
