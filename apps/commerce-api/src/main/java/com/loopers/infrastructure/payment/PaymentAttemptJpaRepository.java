package com.loopers.infrastructure.payment;

import com.loopers.domain.payment.PaymentAttempt;
import com.loopers.domain.payment.PaymentAttemptStatus;
import com.loopers.domain.order.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PaymentAttemptJpaRepository extends JpaRepository<PaymentAttempt, Long> {
    long countByStatus(PaymentAttemptStatus status);

    Optional<PaymentAttempt> findByOrderId(Long orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from PaymentAttempt a where a.orderId = :orderId")
    Optional<PaymentAttempt> findByOrderIdForUpdate(@Param("orderId") Long orderId);

    Optional<PaymentAttempt> findByAttemptKey(String attemptKey);

    List<PaymentAttempt> findByOrderIdIn(Collection<Long> orderIds);

    Optional<PaymentAttempt> findByProviderOrderId(String providerOrderId);

    /** 주어진 주문 상태에 머문 주문을 결제 시도 상태로 묶은 건수와, 결제를 가장 먼저 시작한 시각. 주문이 없는 상태는 결과에 없다. */
    @Query("select a.status as attemptStatus, count(a) as orderCount, min(a.createdAt) as earliestPaymentStart"
        + " from PaymentAttempt a, OrderModel o where o.id = a.orderId and o.status = :status group by a.status")
    List<OrdersByAttemptStatus> summarizeByOrderStatus(@Param("status") OrderStatus status);

    interface OrdersByAttemptStatus {
        PaymentAttemptStatus getAttemptStatus();
        long getOrderCount();
        ZonedDateTime getEarliestPaymentStart();
    }

    @Query("select a from PaymentAttempt a, OrderModel o where o.id = a.orderId and o.status = :status"
        + " and a.createdAt <= :cutoff and a.id > :afterId order by a.id")
    List<PaymentAttempt> findByOrderStatusCreatedBefore(@Param("status") OrderStatus status,
        @Param("cutoff") ZonedDateTime cutoff, @Param("afterId") Long afterId, Pageable pageable);
}
