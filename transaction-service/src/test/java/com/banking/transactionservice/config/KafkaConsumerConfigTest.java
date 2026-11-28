package com.banking.transactionservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KafkaConsumerConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
            .withUserConfiguration(KafkaConsumerConfig.class)
            // no broker in unit tests - don't block startup trying to create the DLT topics
            .withPropertyValues("spring.kafka.admin.auto-create=false");

    @Test
    void errorHandlerIsWiredIntoDefaultListenerContainerFactoryAndDltTopicsDeclared() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            DefaultErrorHandler handler = context.getBean(DefaultErrorHandler.class);
            ConcurrentKafkaListenerContainerFactory<?, ?> factory =
                    context.getBean("kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory.class);
            assertThat(ReflectionTestUtils.getField(factory, "commonErrorHandler")).isSameAs(handler);
            assertThat(ReflectionTestUtils.<java.util.Collection<NewTopic>>invokeMethod(
                    context.getBean(KafkaAdmin.NewTopics.class), "getNewTopics").stream().map(NewTopic::name))
                    .containsExactlyInAnyOrder("verification.required.DLT", "fraud.check.clean.DLT",
                            "fraud.check.failed.DLT", "payment.completed.DLT");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonRetryableFailureGoesStraightToTopicSpecificDeadLetterTopic() {
        KafkaOperations<Object, Object> kafkaOperations = mock(KafkaOperations.class);
        when(kafkaOperations.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        DefaultErrorHandler handler = new KafkaConsumerConfig().kafkaErrorHandler(kafkaOperations);
        ConsumerRecord<Object, Object> record = new ConsumerRecord<>("payment.completed", 0, 7L, "pay-1", "payload");

        boolean recovered = handler.handleOne(new IllegalArgumentException("missing field"), record,
                mock(Consumer.class), mock(MessageListenerContainer.class));

        assertThat(recovered).isTrue();
        ArgumentCaptor<ProducerRecord<Object, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaOperations).send(captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("payment.completed.DLT");
        assertThat(captor.getValue().partition()).isNull();
    }
}
