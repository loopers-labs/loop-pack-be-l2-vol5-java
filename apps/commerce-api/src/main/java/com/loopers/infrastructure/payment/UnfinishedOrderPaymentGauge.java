package com.loopers.infrastructure.payment;

import com.loopers.domain.order.OrderStatus;
import com.loopers.domain.payment.PaymentAttemptStatus;
import com.loopers.infrastructure.payment.PaymentAttemptJpaRepository.OrdersByAttemptStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.metrics.export.ConditionalOnEnabledMetricsExport;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

/**
 * 결제를 시작한 뒤 아직 끝나지 않은(PAYMENT_PENDING) 주문의 건수와 가장 오래된 주문의 경과 시간을 결제 시도 상태별로 낸다.
 * 주문 기준으로 찾으므로 결제 시도가 SUCCESS·FAILED인데 주문 반영(TX C)이 끝나지 않은 주문도 잡힌다.
 * 상태를 나누는 이유는 오래된 한 건이 다른 상태에서 새로 멈춘 주문을 가리지 않게 하려는 것이다.
 * 결제 시도 생성 시각은 시스템 시계로 저장되므로 경과 시간도 시스템 시계로 잰다. 테스트용 고정 Clock 빈과 섞지 않는다.
 * 경과 시간은 집계한 순간에 계산해 저장한다. 읽을 때마다 다시 계산하면 이미 끝난 주문의 경과 시간이 다음 집계까지 늘어난다.
 */
@Slf4j
@Component
@ConditionalOnEnabledMetricsExport("prometheus")
class UnfinishedOrderPaymentGauge {
    private static final Summary NONE = new Summary(0, 0);
    private static final Summary UNAVAILABLE = new Summary(Double.NaN, Double.NaN);

    private final PaymentAttemptJpaRepository attempts;
    private final Clock clock;
    /** 한 번의 집계 결과를 통째로 바꾼다. null이면 집계하지 못한 상태다. */
    private volatile Map<PaymentAttemptStatus, Summary> latest;

    @Autowired
    UnfinishedOrderPaymentGauge(PaymentAttemptJpaRepository attempts, MeterRegistry registry) {
        this(attempts, registry, Clock.systemUTC());
    }

    UnfinishedOrderPaymentGauge(PaymentAttemptJpaRepository attempts, MeterRegistry registry, Clock clock) {
        this.attempts = attempts;
        this.clock = clock;
        for (PaymentAttemptStatus status : PaymentAttemptStatus.values()) {
            Gauge.builder("commerce.payment.orders.unfinished", this, gauge -> gauge.summary(status).orders())
                .tag("status", status.name())
                .description("Orders still in PAYMENT_PENDING by payment attempt status")
                .register(registry);
            Gauge.builder("commerce.payment.orders.unfinished.oldest", this, gauge -> gauge.summary(status).oldestSeconds())
                .tag("status", status.name())
                .baseUnit("seconds")
                .description("Seconds since the earliest payment start among orders still in PAYMENT_PENDING"
                    + " by payment attempt status (0 when none)")
                .register(registry);
        }
    }

    @Scheduled(fixedDelayString = "${commerce.payment.unfinished-order.refresh-delay:5s}")
    void refresh() {
        try {
            Instant now = clock.instant();
            Map<PaymentAttemptStatus, Summary> summaries = new EnumMap<>(PaymentAttemptStatus.class);
            for (OrdersByAttemptStatus row : attempts.summarizeByOrderStatus(OrderStatus.PAYMENT_PENDING)) {
                // 집계 시각을 먼저 읽으므로, 조회 사이에 시작한 주문은 음수가 될 수 있다.
                double seconds = Duration.between(row.getEarliestPaymentStart().toInstant(), now).toMillis() / 1000.0;
                summaries.put(row.getAttemptStatus(), new Summary(row.getOrderCount(), Math.max(0, seconds)));
            }
            latest = summaries;
        } catch (RuntimeException exception) {
            // UNKNOWN 집계와 같은 이유로 다시 던지지 않고 NaN으로 집계 불가를 알린다.
            latest = null;
            log.warn("미완료 주문 결제 상태별 집계 실패: error={}", exception.getClass().getSimpleName());
        }
    }

    private Summary summary(PaymentAttemptStatus status) {
        Map<PaymentAttemptStatus, Summary> current = latest;
        return current == null ? UNAVAILABLE : current.getOrDefault(status, NONE);
    }

    private record Summary(double orders, double oldestSeconds) {}
}
