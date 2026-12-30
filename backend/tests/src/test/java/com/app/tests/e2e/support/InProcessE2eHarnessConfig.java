package com.app.tests.e2e.support;

import com.app.common.constant.ExecutionType;
import com.app.core.executors.BranchTaskExecutor;
import com.app.core.executors.ConditionalTaskExecutor;
import com.app.core.executors.DataTransformTaskExecutor;
import com.app.core.executors.FormTaskExecutor;
import com.app.core.executors.HumanTaskExecutor;
import com.app.core.executors.JoinTaskExecutor;
import com.app.core.executors.WaitTaskExecutor;
import com.app.core.rule.RuleEvaluator;
import com.app.core.service.PinnedWorkflowDefinitionResolver;
import com.app.core.service.VariableResolver;
import com.app.core.service.WorkflowEngine;
import com.app.execution.events.ExecutionEvent;
import com.app.execution.events.ExecutionEventChannels;
import com.app.execution.events.ExecutionEventPublisher;
import com.app.execution.events.ExecutionEventSubscriber;
import com.app.messaging.dispatch.DelayedExecutionMessageDispatcher;
import com.app.messaging.dispatch.ExecutionMessageDispatcher;
import com.app.messaging.dispatch.ExecutionMessageDispatcherRegistry;
import com.app.persistence.connector.ConnectorRegistry;
import com.app.persistence.connector.SystemConnectorManifestSeeder;
import com.app.persistence.service.WorkflowVersionSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.javacrumbs.shedlock.core.LockProvider;
import org.mockito.Mockito;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.RuntimeBeanReference;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-process Spring Boot test configuration that replaces MongoDB, Redis, RabbitMQ, and gRPC
 * with deterministic in-memory equivalents while running the real Servlet filters, controllers,
 * services, {@link WorkflowEngine}, and {@link HumanTaskExecutor}.
 */
@TestConfiguration
@Import({
        ConnectorRegistry.class,
        SystemConnectorManifestSeeder.class,
        WorkflowVersionSnapshotMapper.class,
        PinnedWorkflowDefinitionResolver.class,
        VariableResolver.class,
        RuleEvaluator.class,
        WorkflowEngine.class,
        HumanTaskExecutor.class,
        BranchTaskExecutor.class,
        JoinTaskExecutor.class,
        DataTransformTaskExecutor.class,
        ConditionalTaskExecutor.class,
        FormTaskExecutor.class,
        WaitTaskExecutor.class
})
public class InProcessE2eHarnessConfig {

    @Bean
    public static InMemoryMongoRepositoryRegistrar inMemoryMongoRepositoryRegistrar() {
        return new InMemoryMongoRepositoryRegistrar();
    }

    @Bean
    public InMemoryMongoRepositoryFactory inMemoryMongoRepositoryFactory(
            ObjectProvider<AuditorAware<String>> auditorAwareProvider) {
        return new InMemoryMongoRepositoryFactory(auditorAwareProvider);
    }

    @Bean
    public MeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    @Bean
    public RedisConnectionFactory redisConnectionFactory() {
        return Mockito.mock(RedisConnectionFactory.class);
    }

    @Bean
    @Primary
    public LockProvider lockProvider() {
        return lockConfiguration -> Optional.of(() -> {
            // No-op lock release for in-process E2E harness
        });
    }

    @Bean
    public ExecutionEventSubscriber executionEventSubscriber() {
        return new ExecutionEventSubscriber();
    }

    @Bean
    @Primary
    public ExecutionEventPublisher executionEventPublisher(
            ExecutionEventSubscriber subscriber,
            ObjectMapper objectMapper) {
        return new ExecutionEventPublisher(null, objectMapper) {
            @Override
            public void publish(ExecutionEvent event) {
                try {
                    byte[] payload = objectMapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
                    byte[] channel = ExecutionEventChannels.forExecution(event.executionId())
                            .getBytes(StandardCharsets.UTF_8);
                    subscriber.handleMessage(new DefaultMessage(channel, payload), null);
                } catch (Exception ex) {
                    throw new RuntimeException("Failed to dispatch in-memory execution event", ex);
                }
            }
        };
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService e2eDelayScheduler() {
        return Executors.newScheduledThreadPool(2);
    }

    @Bean
    @Primary
    public DelayedExecutionMessageDispatcher delayedExecutionMessageDispatcher(
            @Lazy WorkflowEngine workflowEngine,
            ScheduledExecutorService e2eDelayScheduler) {
        return new DelayedExecutionMessageDispatcher(null) {
            @Override
            public void dispatch(String executionId, long delayMs) {
                long boundedDelay = Math.min(Math.max(delayMs, 10L), 5000L);
                e2eDelayScheduler.schedule(
                        () -> workflowEngine.processExecution(executionId),
                        boundedDelay,
                        TimeUnit.MILLISECONDS);
            }
        };
    }

    @Bean
    @Primary
    public ExecutionMessageDispatcherRegistry executionMessageDispatcherRegistry(
            @Lazy WorkflowEngine workflowEngine) {
        ExecutionMessageDispatcher syncDispatcher = new ExecutionMessageDispatcher() {
            @Override
            public ExecutionType getType() {
                return ExecutionType.SYNC;
            }

            @Override
            public void dispatch(String executionId) {
                workflowEngine.processExecution(executionId);
            }
        };
        ExecutionMessageDispatcher asyncDispatcher = new ExecutionMessageDispatcher() {
            @Override
            public ExecutionType getType() {
                return ExecutionType.ASYNC;
            }

            @Override
            public void dispatch(String executionId) {
                workflowEngine.processExecution(executionId);
            }
        };
        return new ExecutionMessageDispatcherRegistry(List.of(syncDispatcher, asyncDispatcher));
    }

    /**
     * Scans {@code com.app.persistence.repository} for all {@link MongoRepository} interfaces and
     * registers {@link InMemoryRepositoryFactoryBean} definitions for each one.
     */
    public static class InMemoryMongoRepositoryRegistrar implements BeanDefinitionRegistryPostProcessor {

        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
            ClassPathScanningCandidateComponentProvider scanner =
                    new ClassPathScanningCandidateComponentProvider(false) {
                        @Override
                        protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
                            return beanDefinition.getMetadata().isInterface()
                                    && beanDefinition.getMetadata().isIndependent();
                        }
                    };
            scanner.addIncludeFilter(new AssignableTypeFilter(MongoRepository.class));

            for (BeanDefinition candidate : scanner.findCandidateComponents("com.app.persistence.repository")) {
                String className = candidate.getBeanClassName();
                if (className == null) {
                    continue;
                }
                Class<?> repoInterface;
                try {
                    repoInterface = Class.forName(className);
                } catch (ClassNotFoundException ex) {
                    throw new IllegalStateException("Failed to load repository interface " + className, ex);
                }

                String simpleName = repoInterface.getSimpleName();
                String beanName = Character.toLowerCase(simpleName.charAt(0)) + simpleName.substring(1);

                BeanDefinitionBuilder builder = BeanDefinitionBuilder
                        .genericBeanDefinition(InMemoryRepositoryFactoryBean.class);
                builder.addConstructorArgValue(repoInterface);
                builder.addConstructorArgValue(new RuntimeBeanReference("inMemoryMongoRepositoryFactory"));
                builder.setAutowireMode(org.springframework.beans.factory.support.AbstractBeanDefinition.AUTOWIRE_NO);

                registry.registerBeanDefinition(beanName, builder.getBeanDefinition());
            }
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
            // No-op
        }
    }

    public static class InMemoryRepositoryFactoryBean<T> implements FactoryBean<T> {

        private final Class<T> repositoryInterface;
        private final InMemoryMongoRepositoryFactory factory;

        public InMemoryRepositoryFactoryBean(Class<T> repositoryInterface, InMemoryMongoRepositoryFactory factory) {
            this.repositoryInterface = repositoryInterface;
            this.factory = factory;
        }

        @Override
        public T getObject() {
            return factory.createRepository(repositoryInterface);
        }

        @Override
        public Class<?> getObjectType() {
            return repositoryInterface;
        }

        @Override
        public boolean isSingleton() {
            return true;
        }
    }
}
