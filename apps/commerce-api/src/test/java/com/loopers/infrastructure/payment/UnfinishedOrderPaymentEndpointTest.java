package com.loopers.infrastructure.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loopers.application.order.OrderFacade;
import com.loopers.application.order.OrderPaymentTransactions;
import com.loopers.application.user.UserRegistrationService;
import com.loopers.domain.brand.BrandModel;
import com.loopers.domain.payment.PaymentAttemptStatus;
import com.loopers.domain.product.ProductModel;
import com.loopers.infrastructure.brand.BrandJpaRepository;
import com.loopers.infrastructure.product.ProductJpaRepository;
import com.loopers.support.payment.FakePaymentServer;
import com.loopers.utils.DatabaseCleanUp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/** Grafana가 읽는 지표 이름과 status label이 실제 /actuator/prometheus 응답에 있는지 확인한다. 집계는 테스트가 직접 실행한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"management.server.port=0", "commerce.payment.unfinished-order.refresh-delay=1h"})
@AutoConfigureObservability(tracing = false)
class UnfinishedOrderPaymentEndpointTest {

    private static final String COUNT = "commerce_payment_orders_unfinished";
    private static final String OLDEST = "commerce_payment_orders_unfinished_oldest_seconds";
    private static final FakePaymentServer PG = startPg();

    @DynamicPropertySource
    static void pgUrl(DynamicPropertyRegistry registry) {
        registry.add("commerce.payment.pg.base-url", PG::baseUrl);
    }

    @MockitoSpyBean private OrderPaymentTransactions paymentTransactions;
    @Autowired private UnfinishedOrderPaymentGauge sampler;
    @Autowired private OrderFacade orderFacade;
    @Autowired private UserRegistrationService registration;
    @Autowired private BrandJpaRepository brands;
    @Autowired private ProductJpaRepository products;
    @Autowired private PaymentAttemptJpaRepository attempts;
    @Autowired private DatabaseCleanUp databaseCleanUp;
    @LocalManagementPort private int managementPort;

    private Long userId;
    private Long productId;

    @BeforeEach
    void setUp() {
        PG.reset();
        userId = registration.register().getId();
        Long brandId = brands.save(new BrandModel("나이키", null)).getId();
        productId = products.save(new ProductModel(brandId, "양말", 1_000L, 10)).getId();
    }

    @AfterEach
    void tearDown() {
        databaseCleanUp.truncateAllTables();
    }

    @AfterAll
    static void stopPg() throws InterruptedException {
        PG.close();
    }

    @Test
    void everyStatusIsExposedWithItsOwnCountAndElapsed() throws Exception {
        sampler.refresh();
        String before = prometheus();
        assertThat(byStatus(before, COUNT)).hasSize(PaymentAttemptStatus.values().length).allSatisfy((status, value) ->
            assertThat(value).as(status).isZero());
        assertThat(byStatus(before, OLDEST)).hasSize(PaymentAttemptStatus.values().length).allSatisfy((status, value) ->
            assertThat(value).as(status).isZero());

        stopAtEachStage();
        sampler.refresh();
        String after = prometheus();
        assertThat(byStatus(after, COUNT)).containsExactlyInAnyOrderEntriesOf(
            Map.of("REQUESTED", 1.0, "UNKNOWN", 1.0, "PENDING", 1.0, "SUCCESS", 1.0, "FAILED", 0.0));
        Map<String, Double> oldest = byStatus(after, OLDEST);
        assertThat(oldest.keySet()).containsExactlyInAnyOrderElementsOf(
            Arrays.stream(PaymentAttemptStatus.values()).map(Enum::name).toList());
        for (String status : List.of("REQUESTED", "UNKNOWN", "PENDING", "SUCCESS")) {
            assertThat(oldest.get(status)).as(status).isBetween(0.001, 60.0);
        }
        assertThat(oldest.get("FAILED")).isZero();
    }

    @Test
    void everyPaymentMetricInTheDashboardIsExposed() throws Exception {
        String dashboard = new ObjectMapper()
            .readTree(Path.of("../../docker/grafana/provisioning/dashboards/commerce-api.json").toFile()).findValues("expr").toString();
        Set<String> used = new TreeSet<>();
        Pattern.compile("commerce_payment_\\w+").matcher(dashboard).results().forEach(match -> used.add(match.group()));
        assertThat(used).contains(COUNT, OLDEST);

        List<String> lines = prometheus().lines().toList();
        assertThat(used).allSatisfy(name -> assertThat(lines).as(name).anyMatch(line -> line.startsWith(name + "{")));
    }

    /** 생성 응답 저장 실패, 응답 유실, PG 미완료, 주문 반영 실패를 한 건씩 남긴다. */
    private void stopAtEachStage() {
        Long requested = order();
        doThrow(new IllegalStateException("생성 응답 저장 실패 주입"))
            .when(paymentTransactions).recordCreateResponse(eq(requested), any());
        assertThatThrownBy(() -> confirm(requested)).isInstanceOf(IllegalStateException.class);

        PG.dropNextCreateResponse();
        confirm(order());

        confirm(order());

        Long unapplied = order();
        confirm(unapplied);
        PG.changeStatus(attempts.findByOrderId(unapplied).orElseThrow().getTransactionKey(), "SUCCESS");
        doThrow(new IllegalStateException("주문 반영 실패 주입")).when(paymentTransactions).applyRecordedResult(unapplied);
        assertThatThrownBy(() -> orderFacade.reconcile(userId, unapplied)).isInstanceOf(IllegalStateException.class);
    }

    private Long order() {
        return orderFacade.create(userId, List.of(new OrderFacade.OrderLine(productId, 1))).id();
    }

    private void confirm(Long orderId) {
        orderFacade.confirm(userId, orderId, new OrderFacade.PaymentCommand("attempt-" + orderId, "TEST", "0000-0000-0000-0000"));
    }

    private String prometheus() throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus")).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static Map<String, Double> byStatus(String prometheus, String metric) {
        Map<String, Double> values = new TreeMap<>();
        Pattern.compile("(?m)^" + metric + "\\{[^}]*status=\"([A-Z]+)\"[^}]*} (\\S+)$").matcher(prometheus).results()
            .forEach(match -> values.put(match.group(1), Double.valueOf(match.group(2))));
        return values;
    }

    private static FakePaymentServer startPg() {
        try {
            return new FakePaymentServer();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
