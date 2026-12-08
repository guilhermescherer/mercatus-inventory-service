package com.mercatus.inventory.infrastructure.messaging.config;

import com.mercatus.inventory.infrastructure.messaging.contract.ContractViolationException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.List;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

enum ConsumerFailure {

    CONTRACT,
    INFRASTRUCTURE,
    DEFECT;

    private static final List<Class<? extends Throwable>> INFRASTRUCTURE_FAILURES = List.of(
            TransientDataAccessException.class,
            RecoverableDataAccessException.class,
            DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class,
            SQLTransientException.class,
            SQLRecoverableException.class);

    static ConsumerFailure of(Throwable error) {
        boolean infrastructure = false;

        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ContractViolationException) {
                return CONTRACT;
            }
            if (isInfrastructure(cause)) {
                infrastructure = true;
            }
        }

        return infrastructure ? INFRASTRUCTURE : DEFECT;
    }

    BackOff backOff() {
        return switch (this) {
            case CONTRACT -> new FixedBackOff(0, 0);
            case INFRASTRUCTURE -> {
                var backOff = new ExponentialBackOff(1_000, 2.0);
                backOff.setMaxInterval(30_000);
                yield backOff;
            }
            case DEFECT -> {
                var backOff = new ExponentialBackOffWithMaxRetries(2);
                backOff.setInitialInterval(1_000);
                backOff.setMultiplier(2.0);
                yield backOff;
            }
        };
    }

    private static boolean isInfrastructure(Throwable cause) {
        return INFRASTRUCTURE_FAILURES.stream().anyMatch(type -> type.isInstance(cause));
    }
}
