package com.cezar.orders.order;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface OrderRepository extends JpaRepository<Order, UUID> {

    /** The status is written into the query because PostgreSQL's partial index does not match a parameter. */
    @Query("select count(o) from Order o where o.customerId = :customerId and o.status = com.cezar.orders.order.OrderStatus.PENDING_PAYMENT")
    long countUnpaid(long customerId);

    /** The order and its items in one query. */
    @Query("select o from Order o left join fetch o.items where o.id = :id")
    Optional<Order> findWithItems(UUID id);

    /** Every status change takes this lock first, so payment, cancellation and expiry queue up per order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findForUpdate(UUID id);
}
