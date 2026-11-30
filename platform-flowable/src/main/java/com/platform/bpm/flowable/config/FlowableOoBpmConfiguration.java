package com.platform.bpm.flowable.config;

import com.platform.bpm.exposer.outbox.OutboxFlowableEventListener;
import com.platform.bpm.flowable.el.DynamicObjectELResolver;
import org.flowable.cmmn.spring.SpringCmmnEngineConfiguration;
import org.flowable.common.engine.api.delegate.event.FlowableEventListener;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.flowable.spring.boot.EngineConfigurationConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * Wires {@link DynamicObjectELResolver} and {@link OutboxFlowableEventListener}
 * into both Flowable 8 BPMN Process Engine and CMMN Case Engine using
 * Flowable 8's native {@code addPreDefaultELResolver} hook.
 */
@Configuration
public class FlowableOoBpmConfiguration {

    @Bean
    public EngineConfigurationConfigurer<SpringProcessEngineConfiguration> obpmProcessEngineConfigurer(
            DynamicObjectELResolver dynamicObjectELResolver,
            OutboxFlowableEventListener outboxEventListener) {

        return config -> {
            config.addPreDefaultELResolver(dynamicObjectELResolver);

            List<FlowableEventListener> listeners = config.getEventListeners() != null
                    ? new ArrayList<>(config.getEventListeners())
                    : new ArrayList<>();
            listeners.add(outboxEventListener);
            config.setEventListeners(listeners);
        };
    }

    @Bean
    public EngineConfigurationConfigurer<SpringCmmnEngineConfiguration> obpmCmmnEngineConfigurer(
            DynamicObjectELResolver dynamicObjectELResolver,
            OutboxFlowableEventListener outboxEventListener) {

        return config -> {
            config.addPreDefaultELResolver(dynamicObjectELResolver);

            List<FlowableEventListener> listeners = config.getEventListeners() != null
                    ? new ArrayList<>(config.getEventListeners())
                    : new ArrayList<>();
            listeners.add(outboxEventListener);
            config.setEventListeners(listeners);
        };
    }
}
