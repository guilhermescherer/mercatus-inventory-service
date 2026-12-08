package com.mercatus.inventory.infrastructure.messaging.config;

import com.mercatus.inventory.infrastructure.messaging.contract.ContractViolationException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOffExecution;

import static org.assertj.core.api.Assertions.assertThat;

class ConsumerFailureTest {

    @Test
    void contractViolationIsAContractFailure() {
        assertThat(ConsumerFailure.of(new ContractViolationException("orderId is required")))
                .isEqualTo(ConsumerFailure.CONTRACT);
    }

    @Test
    void failuresAreFoundInsideTheListenerWrapper() {
        assertThat(ConsumerFailure.of(wrapped(new ContractViolationException("bad"))))
                .isEqualTo(ConsumerFailure.CONTRACT);
        assertThat(ConsumerFailure.of(wrapped(new CannotAcquireLockException("locked"))))
                .isEqualTo(ConsumerFailure.INFRASTRUCTURE);
    }

    @Test
    void contractWinsOverInfrastructureInTheSameChain() {
        var error = new CannotCreateTransactionException("no transaction",
                new ContractViolationException("bad"));

        assertThat(ConsumerFailure.of(wrapped(error))).isEqualTo(ConsumerFailure.CONTRACT);
    }

    @Test
    void unavailableDatabaseIsAnInfrastructureFailure() {
        assertThat(List.of(
                new CannotCreateTransactionException("no connection"),
                new DataAccessResourceFailureException("database down"),
                new QueryTimeoutException("timeout"),
                new CannotAcquireLockException("lock timeout"),
                new ObjectOptimisticLockingFailureException("Aggregate", "id"),
                new RecoverableDataAccessException("recoverable"),
                new IllegalStateException("wrapped", new SQLTransientConnectionException("no connection")),
                new IllegalStateException("wrapped", new SQLRecoverableException("connection lost"))))
                .allSatisfy(error -> assertThat(ConsumerFailure.of(error)).isEqualTo(ConsumerFailure.INFRASTRUCTURE));
    }

    @Test
    void anythingElseIsADefect() {
        assertThat(List.of(
                new DataIntegrityViolationException("constraint"),
                new IllegalStateException("bug"),
                new NullPointerException()))
                .allSatisfy(error -> assertThat(ConsumerFailure.of(wrapped(error))).isEqualTo(ConsumerFailure.DEFECT));
    }

    @Test
    void contractFailureIsNotRetried() {
        assertThat(intervals(ConsumerFailure.CONTRACT, 5)).isEmpty();
    }

    @Test
    void defectIsRetriedTwiceAfterOneAndTwoSeconds() {
        assertThat(intervals(ConsumerFailure.DEFECT, 5)).containsExactly(1_000L, 2_000L);
    }

    @Test
    void infrastructureFailureIsRetriedForeverUpToThirtySeconds() {
        var intervals = intervals(ConsumerFailure.INFRASTRUCTURE, 100);

        assertThat(intervals).hasSize(100);
        assertThat(intervals.subList(0, 6)).containsExactly(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L);
        assertThat(intervals).allSatisfy(interval -> assertThat(interval).isLessThanOrEqualTo(30_000L));
    }

    private static ListenerExecutionFailedException wrapped(Throwable error) {
        return new ListenerExecutionFailedException("Listener failed", error);
    }

    private static List<Long> intervals(ConsumerFailure failure, int limit) {
        BackOffExecution execution = failure.backOff().start();
        List<Long> intervals = new ArrayList<>();

        for (int i = 0; i < limit; i++) {
            long next = execution.nextBackOff();
            if (next == BackOffExecution.STOP) {
                break;
            }
            intervals.add(next);
        }

        return intervals;
    }
}
