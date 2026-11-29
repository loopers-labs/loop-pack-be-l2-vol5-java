package com.loopers.infrastructure.payment;

import com.loopers.domain.order.OrderStatus;
import com.loopers.domain.payment.PaymentAttemptStatus;
import com.loopers.infrastructure.payment.PaymentAttemptJpaRepository.OrdersByAttemptStatus;
import com.loopers.support.TestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UnfinishedOrderPaymentGaugeTest {
    /** Micrometer는 gauge 대상을 약한 참조로 잡는다. 검증 중에 GC되지 않도록 필드로 붙잡는다. */
    private UnfinishedOrderPaymentGauge sampler;

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void countAndElapsedAreFixedAtEachRefreshAndFailureIsUnavailable(CapturedOutput output) {
        var attempts = mock(PaymentAttemptJpaRepository.class);
        List<OrdersByAttemptStatus> requested = List.of(new Row(PaymentAttemptStatus.REQUESTED, 2, Instant.EPOCH));
        when(attempts.summarizeByOrderStatus(OrderStatus.PAYMENT_PENDING))
            .thenReturn(requested)
            .thenReturn(requested)
            .thenThrow(new DataAccessResourceFailureException("DB unavailable"))
            .thenReturn(List.of());
        var clock = new TestClock();
        clock.advance(Duration.ofSeconds(30));
        var registry = new SimpleMeterRegistry();
        try {
            sampler = new UnfinishedOrderPaymentGauge(attempts, registry, clock);
            assertEveryStatusIs(registry, Double.NaN);

            sampler.refresh();
            assertThat(count(registry, PaymentAttemptStatus.REQUESTED)).isEqualTo(2);
            assertThat(oldest(registry, PaymentAttemptStatus.REQUESTED)).isEqualTo(30.0);
            assertThat(count(registry, PaymentAttemptStatus.UNKNOWN)).isZero();
            assertThat(oldest(registry, PaymentAttemptStatus.UNKNOWN)).isZero();
            // 다음 집계 전에는 값이 그대로다. 그 사이 주문이 끝났어도 경과 시간이 늘어나지 않는다.
            clock.advance(Duration.ofSeconds(5));
            assertThat(oldest(registry, PaymentAttemptStatus.REQUESTED)).isEqualTo(30.0);
            sampler.refresh();
            assertThat(oldest(registry, PaymentAttemptStatus.REQUESTED)).isEqualTo(35.0);

            sampler.refresh();
            assertEveryStatusIs(registry, Double.NaN);
            assertThat(output).contains("미완료 주문 결제 상태별 집계 실패: error=DataAccessResourceFailureException");
            assertThat(output).doesNotContain("at com.loopers");

            sampler.refresh();
            assertEveryStatusIs(registry, 0);
        } finally {
            registry.close();
        }
    }

    @Test
    void orderStartedAfterTheClockWasReadIsNotNegative() {
        var attempts = mock(PaymentAttemptJpaRepository.class);
        when(attempts.summarizeByOrderStatus(OrderStatus.PAYMENT_PENDING))
            .thenReturn(List.of(new Row(PaymentAttemptStatus.REQUESTED, 1, Instant.EPOCH.plusMillis(10))));
        var registry = new SimpleMeterRegistry();
        try {
            sampler = new UnfinishedOrderPaymentGauge(attempts, registry, new TestClock());
            sampler.refresh();
            assertThat(count(registry, PaymentAttemptStatus.REQUESTED)).isOne();
            assertThat(oldest(registry, PaymentAttemptStatus.REQUESTED)).isZero();
        } finally {
            registry.close();
        }
    }

    /** NaN끼리도 같다고 보도록 기본형이 아닌 Double로 비교한다. */
    private static void assertEveryStatusIs(SimpleMeterRegistry registry, double expected) {
        for (PaymentAttemptStatus status : PaymentAttemptStatus.values()) {
            assertThat(Double.valueOf(count(registry, status))).as("%s count", status).isEqualTo(Double.valueOf(expected));
            assertThat(Double.valueOf(oldest(registry, status))).as("%s oldest", status).isEqualTo(Double.valueOf(expected));
        }
    }

    private static double count(SimpleMeterRegistry registry, PaymentAttemptStatus status) {
        return registry.get("commerce.payment.orders.unfinished").tag("status", status.name()).gauge().value();
    }

    private static double oldest(SimpleMeterRegistry registry, PaymentAttemptStatus status) {
        return registry.get("commerce.payment.orders.unfinished.oldest").tag("status", status.name()).gauge().value();
    }

    private record Row(PaymentAttemptStatus status, long count, Instant start) implements OrdersByAttemptStatus {
        @Override public PaymentAttemptStatus getAttemptStatus() { return status; }
        @Override public long getOrderCount() { return count; }
        @Override public ZonedDateTime getEarliestPaymentStart() { return start.atZone(ZoneOffset.UTC); }
    }
}
