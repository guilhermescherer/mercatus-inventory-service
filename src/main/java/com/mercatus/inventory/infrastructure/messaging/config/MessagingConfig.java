package com.mercatus.inventory.infrastructure.messaging.config;

import com.mercatus.inventory.infrastructure.messaging.contract.ContractReader;
import com.mercatus.inventory.infrastructure.messaging.contract.ContractViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ProducerListener;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableConfigurationProperties(MessagingProperties.class)
class MessagingConfig {

    private static final Logger log = LoggerFactory.getLogger(MessagingConfig.class);

    @Bean
    ContractReader contractReader(JsonMapper jsonMapper) {
        return new ContractReader(jsonMapper);
    }

    @Bean
    DefaultKafkaProducerFactoryCustomizer producerCloseTimeout() {
        return factory -> factory.setPhysicalCloseTimeout(5);
    }

    @Bean
    ProducerListener<Object, Object> silentProducerListener() {
        return new ProducerListener<>() {
        };
    }

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka) {
        var deadLetters = new DeadLetterPublishingRecoverer(kafka);

        var handler = new DefaultErrorHandler((record, error) -> {
            deadLetters.accept(record, error);
            log.error("Message {}-{}@{} with key {} sent to dead letter topic after {} failure: {}",
                    record.topic(), record.partition(), record.offset(), record.key(), ConsumerFailure.of(error),
                    rootMessage(error));
        }, ConsumerFailure.DEFECT.backOff());
        handler.setBackOffFunction((record, error) -> ConsumerFailure.of(error).backOff());
        handler.addNotRetryableExceptions(ContractViolationException.class);
        handler.setCommitRecovered(true);

        return handler;
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;

        while (current.getCause() != null) {
            current = current.getCause();
        }

        return current.getMessage();
    }
}
