package com.loopers.infrastructure.payment;

import com.loopers.application.order.OrderFacade;
import com.loopers.application.order.OrderPaymentTransactions;
import com.loopers.application.user.UserRegistrationService;
import com.loopers.domain.brand.BrandModel;
import com.loopers.domain.order.OrderModel;
import com.loopers.domain.order.OrderStatus;
import com.loopers.domain.order.ReservationStatus;
import com.loopers.domain.payment.PaymentAttempt;
import com.loopers.domain.payment.PaymentAttemptStatus;
import com.loopers.domain.product.ProductModel;
import com.loopers.infrastructure.brand.BrandJpaRepository;
import com.loopers.infrastructure.order.OrderJpaRepository;
import com.loopers.infrastructure.product.ProductJpaRepository;
import com.loopers.support.payment.FakePaymentServer;
import com.loopers.utils.DatabaseCleanUp;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static com.loopers.domain.payment.PaymentAttemptStatus.PENDING;
import static com.loopers.domain.payment.PaymentAttemptStatus.REQUESTED;
import static com.loopers.domain.payment.PaymentAttemptStatus.SUCCESS;
import static com.loopers.domain.payment.PaymentAttemptStatus.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/** 원인이 다른 미완료 주문이 결제 시도 상태별 gauge에 따로 드러나는지, 오래된 한 건에 가려지지 않는지 실제 MySQL로 확인한다. */
@SpringBootTest
class UnfinishedOrderPaymentGaugeIntegrationTest {

    private static final FakePaymentServer PG = startPg();

    @DynamicPropertySource
    static void pgUrl(DynamicPropertyRegistry registry) {
        registry.add("commerce.payment.pg.base-url", PG::baseUrl);
    }

    @MockitoSpyBean private OrderPaymentTransactions paymentTransactions;
    @Autowired private OrderFacade orderFacade;
    @Autowired private UserRegistrationService registration;
    @Autowired private BrandJpaRepository brands;
    @Autowired private ProductJpaRepository products;
    @Autowired private OrderJpaRepository orders;
    @Autowired private PaymentAttemptJpaRepository attempts;
    @Autowired private ResilientPaymentProvider paymentProvider;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DatabaseCleanUp databaseCleanUp;

    private SimpleMeterRegistry registry;
    private UnfinishedOrderPaymentGauge sampler;
    private Long userId;
    private Long productId;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        // 시계를 30초 앞으로 둬 기다리지 않고 경과 시간을 확인한다. 시간대가 어긋나면 기대 범위를 벗어난다.
        sampler = new UnfinishedOrderPaymentGauge(attempts, registry, Clock.offset(Clock.systemUTC(), Duration.ofSeconds(30)));
        PG.reset();
        paymentProvider.lookupCircuitBreaker().reset();
        userId = registration.register().getId();
        Long brandId = brands.save(new BrandModel("나이키", null)).getId();
        productId = products.save(new ProductModel(brandId, "양말", 1_000L, 10)).getId();
    }

    @AfterEach
    void tearDown() {
        registry.close();
        databaseCleanUp.truncateAllTables();
    }

    @AfterAll
    static void stopPg() throws InterruptedException {
        PG.close();
    }

    @Test
    void orderApplyFailureAloneIsVisibleUntilTheOrderIsFinished() {
        sampler.refresh();
        assertThat(overallOldest()).isZero();

        Long orderId = orderApplyFailure();
        assertThat(attempts.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(SUCCESS);
        assertThat(orders.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
        sampler.refresh();
        assertThat(count(SUCCESS)).isOne();
        assertThat(oldest(SUCCESS)).isBetween(30.0, 60.0);
        assertThat(attempts.countByStatus(UNKNOWN)).isZero();
        System.out.printf("[tx-c-only-gauge] unknownCount=0 successCount=%.0f successOldest=%.3f%n", count(SUCCESS), oldest(SUCCESS));

        // 결과가 이미 저장된 주문은 PG를 조회할 수 없어도 마칠 수 있다.
        PaymentAttempt stored = attempts.findByOrderId(orderId).orElseThrow();
        int lookups = PG.lookupCalls();
        int creates = PG.createCalls();
        PG.down();
        assertThat(orderFacade.reconcile(userId, orderId).isFinished()).isTrue();

        // runbook 4절의 완료 기준. PG와 대조할 수 없으므로 저장된 결과가 복구 전후로 같은지 본다.
        PaymentAttempt recovered = attempts.findByOrderId(orderId).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(SUCCESS);
        assertThat(recovered.getTransactionKey()).isNotBlank().isEqualTo(stored.getTransactionKey());
        assertThat(recovered.getAmount()).isEqualTo(stored.getAmount());
        OrderModel order = orders.findById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order.getReservationStatus()).isEqualTo(ReservationStatus.CONSUMED);
        assertThat(PG.lookupCalls()).isEqualTo(lookups);
        assertThat(PG.createCalls()).isEqualTo(creates);
        sampler.refresh();
        assertThat(count(SUCCESS)).isZero();
        assertThat(overallOldest()).isZero();
    }

    @Test
    void oldUnknownDoesNotHideOrdersNewlyStuckForOtherReasons() {
        unknown(10);
        sampler.refresh();
        print("before");
        assertThat(overallOldest()).isBetween(630.0, 660.0);
        assertThat(List.of(count(REQUESTED), count(PENDING), count(SUCCESS))).containsOnly(0.0);

        createSaveFailure();
        pending();
        orderApplyFailure();
        sampler.refresh();
        print("after");

        // 전체에서 가장 오래된 시간은 여전히 UNKNOWN이라, 새로 멈춘 세 건은 상태별 값에서만 드러난다.
        assertThat(overallOldest()).isEqualTo(oldest(UNKNOWN)).isBetween(630.0, 660.0);
        assertThat(count(UNKNOWN)).isOne();
        for (PaymentAttemptStatus status : List.of(REQUESTED, PENDING, SUCCESS)) {
            assertThat(count(status)).as("%s count", status).isOne();
            assertThat(oldest(status)).as("%s oldest", status).isBetween(30.0, 60.0);
        }
    }

    @Test
    void countRevealsNewOrderHiddenByOlderOneInTheSameStatus() {
        unknown(10);
        sampler.refresh();
        assertThat(count(UNKNOWN)).isOne();

        unknown(0);
        sampler.refresh();
        print("same-status");
        assertThat(oldest(UNKNOWN)).isBetween(630.0, 660.0);
        assertThat(count(UNKNOWN)).isEqualTo(2);
    }

    private void unknown(int minutesAgo) {
        PG.dropNextCreateResponse();
        Long orderId = order();
        confirm(orderId);
        jdbc.update("UPDATE payment_attempt SET created_at = created_at - INTERVAL ? MINUTE WHERE order_id = ?", minutesAgo, orderId);
    }

    private void createSaveFailure() {
        Long orderId = order();
        doThrow(new IllegalStateException("생성 응답 저장 실패 주입"))
            .when(paymentTransactions).recordCreateResponse(eq(orderId), any());
        assertThatThrownBy(() -> confirm(orderId)).isInstanceOf(IllegalStateException.class);
    }

    private void pending() {
        confirm(order());
    }

    private Long orderApplyFailure() {
        Long orderId = order();
        confirm(orderId);
        PG.changeStatus(attempts.findByOrderId(orderId).orElseThrow().getTransactionKey(), "SUCCESS");
        doThrow(new IllegalStateException("주문 반영 실패 주입")).doCallRealMethod()
            .when(paymentTransactions).applyRecordedResult(orderId);
        assertThatThrownBy(() -> orderFacade.reconcile(userId, orderId)).isInstanceOf(IllegalStateException.class);
        return orderId;
    }

    private Long order() {
        return orderFacade.create(userId, List.of(new OrderFacade.OrderLine(productId, 1))).id();
    }

    private void confirm(Long orderId) {
        orderFacade.confirm(userId, orderId, new OrderFacade.PaymentCommand("attempt-" + orderId, "TEST", "0000-0000-0000-0000"));
    }

    private double count(PaymentAttemptStatus status) {
        return registry.get("commerce.payment.orders.unfinished").tag("status", status.name()).gauge().value();
    }

    private double oldest(PaymentAttemptStatus status) {
        return registry.get("commerce.payment.orders.unfinished.oldest").tag("status", status.name()).gauge().value();
    }

    private double overallOldest() {
        return Arrays.stream(PaymentAttemptStatus.values()).mapToDouble(this::oldest).max().orElseThrow();
    }

    private void print(String phase) {
        for (PaymentAttemptStatus status : PaymentAttemptStatus.values()) {
            System.out.printf("[status-gauge] phase=%s status=%s count=%.0f oldest=%.3f%n", phase, status, count(status), oldest(status));
        }
        System.out.printf("[status-gauge] phase=%s overallOldest=%.3f%n", phase, overallOldest());
    }

    private static FakePaymentServer startPg() {
        try {
            return new FakePaymentServer();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
