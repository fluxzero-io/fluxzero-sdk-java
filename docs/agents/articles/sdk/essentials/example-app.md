# Example application

One application that uses the standard constructs from `/docs/sdk/essentials` together. Copy the shape of these
classes. In Kotlin, use data classes with `copy(...)` and the same annotations; see
`/docs/sdk/entities/kotlin-models`.

A shop with two domains. `ordering` owns orders and shipments. `payments` connects an order to an external payment
provider. Payloads and typed IDs are in `<domain>.api`, Models in `<domain>.api.model`, and separate handlers and
endpoints in `<domain>`. `Sender`, `Role` and `@RequiresRole` come from the starter app.

## Model

An order must be paid within 30 minutes. The `@Deadline` sends `ExpireOrder` at `paymentDueAt` and is cancelled as
soon as the status changes.

```java
package com.example.shop.ordering.api.model;

import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.ExpireOrder;
import com.example.shop.ordering.api.OrderId;
import io.fluxzero.common.search.Sortable;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.scheduling.Deadline;
import io.fluxzero.sdk.scheduling.Schedule;
import lombok.With;

import java.time.Instant;

@Model(searchable = true)
@With
public record Order(@EntityId OrderId orderId,
                    UserId customerId,
                    OrderDetails details,
                    OrderStatus status,
                    @Sortable Instant paymentDueAt) {

    @Deadline
    Schedule paymentExpiry() {
        return status == OrderStatus.AWAITING_PAYMENT ? new Schedule(new ExpireOrder(orderId), paymentDueAt) : null;
    }
}
```

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import io.fluxzero.sdk.modeling.Id;

public class OrderId extends Id<Order> {
    public OrderId(String id) {
        super(id);
    }
}
```

```java
package com.example.shop.ordering.api.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record OrderDetails(@NotBlank String deliveryAddress, @NotNull @Positive BigDecimal amount) {
}
```

A shipment belongs to an order. It is its own Model that points to the order with `@Parent`; `Order` has no list
of shipments. `Fluxzero.loadGraph(orderId)` returns the order with its shipments under `shipments`.

```java
package com.example.shop.ordering.api.model;

import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.ShipmentId;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.Parent;

@Model
public record Shipment(@EntityId ShipmentId shipmentId,
                       @Parent(pathInParent = "shipments") OrderId orderId,
                       String carrier) {
}
```

## Commands that change a Model

Create: no current Model as parameter.

```java
package com.example.shop.ordering.api;

import com.example.shop.authentication.RequiresRole;
import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderDetails;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.time.Duration;
import java.time.Instant;

@RequiresRole(Role.CUSTOMER)
public record PlaceOrder(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @Apply
    Order apply(Sender sender, Instant timestamp) {
        return new Order(orderId, sender.userId(), details, OrderStatus.AWAITING_PAYMENT,
                         timestamp.plus(Duration.ofMinutes(30)));
    }
}
```

Update: the current Model is a parameter. `@AssertLegal` refuses the command.

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.validation.constraints.NotNull;

public record MarkOrderPaid(@NotNull OrderId orderId) {
    @AssertLegal
    void assertAwaitingPayment(Order order) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            throw new IllegalCommandException("This order is not awaiting payment");
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.PAID);
    }
}
```

Create a child, checked against its parent.

```java
package com.example.shop.ordering.api;

import com.example.shop.authentication.RequiresRole;
import com.example.shop.authentication.Role;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import com.example.shop.ordering.api.model.Shipment;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

@RequiresRole(Role.MANAGER)
public record ShipOrder(@NotNull ShipmentId shipmentId, @NotNull OrderId orderId, @NotBlank String carrier) {
    @AssertLegal
    void assertPaid(Order order) {
        if (order.status() != OrderStatus.PAID) {
            throw new IllegalCommandException("Only a paid order can be shipped");
        }
    }

    @Apply
    Shipment apply() {
        return new Shipment(shipmentId, orderId, carrier);
    }
}
```

The deadline command. `@InterceptApply` returns `null` to ignore it when the order is no longer waiting.

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import jakarta.validation.constraints.NotNull;

public record ExpireOrder(@NotNull OrderId orderId) {
    @InterceptApply
    Object ignoreUnlessAwaitingPayment(Order order) {
        return order.status() == OrderStatus.AWAITING_PAYMENT ? this : null;
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.EXPIRED);
    }
}
```

## Standalone command

A command that does not change a Model handles itself. `NotifyCustomer`, used below, has the same shape.

```java
package com.example.shop.payments.api;

import com.example.shop.ordering.api.OrderId;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.web.WebRequest;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record RequestPayment(@NotNull OrderId orderId, @NotNull @Positive BigDecimal amount)
        implements Request<String> {
    @HandleCommand
    String handle() {
        var response = Fluxzero.sendWebRequestAndWait(
                WebRequest.post(ApplicationProperties.requireProperty("payments.url"))
                        .contentType("application/json")
                        .body(this)
                        .build());
        if (response.getStatus() != 201) {
            throw new IllegalStateException("Payment provider returned HTTP " + response.getStatus());
        }
        return response.getPayloadAs(String.class);
    }
}
```

## Queries

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.NotNull;

public record GetOrder(@NotNull OrderId orderId) implements Request<Order> {
    @HandleQuery
    Order handle() {
        return Fluxzero.loadModel(orderId).get();
    }
}
```

```java
package com.example.shop.ordering.api;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import java.util.List;

public record FindOrders(OrderStatus status, @Min(1) @Max(100) int limit) implements Request<List<Order>> {
    @HandleQuery
    List<Order> handle(Sender sender) {
        var search = Fluxzero.search(Order.class);
        if (sender.role() != Role.MANAGER) {
            search = search.match(sender.userId(), "customerId");
        }
        if (status != null) {
            search = search.match(status, "status");
        }
        return search.sortBy("paymentDueAt", true).fetch(limit, Order.class);
    }
}
```

## Handler

```java
package com.example.shop.ordering;

import com.example.shop.ordering.api.NotifyCustomer;
import com.example.shop.ordering.api.ShipOrder;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.springframework.stereotype.Component;

@Component
@Consumer(name = "order-notifications")
class OrderNotifications {
    @HandleEvent
    void on(ShipOrder event) {
        Fluxzero.sendCommandAndWait(new NotifyCustomer(event.orderId(), "Your order is on its way"));
    }
}
```

## Stateful handler that connects two domains

It starts when an order is placed, remembers the provider's reference, and ends when the payment arrives or the
order expires. `PaymentReceived` is an event with a `paymentReference` property, published when the provider
calls back.

```java
package com.example.shop.payments;

import com.example.shop.ordering.api.ExpireOrder;
import com.example.shop.ordering.api.MarkOrderPaid;
import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.payments.api.PaymentReceived;
import com.example.shop.payments.api.RequestPayment;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.Stateful;

@Stateful
@Consumer(name = "payment-process")
public record PaymentProcess(@EntityId @Association OrderId orderId,
                             @Association String paymentReference) {
    @HandleEvent
    static PaymentProcess on(PlaceOrder event) {
        String paymentReference = Fluxzero.sendCommandAndWait(
                new RequestPayment(event.orderId(), event.details().amount()));
        return new PaymentProcess(event.orderId(), paymentReference);
    }

    @HandleEvent
    PaymentProcess on(PaymentReceived event) {
        Fluxzero.sendCommandAndWait(new MarkOrderPaid(orderId));
        return null;
    }

    @HandleEvent
    PaymentProcess on(ExpireOrder event) {
        return null;
    }
}
```

## Stateful handler as a view

The static method runs when no instance exists for the carrier yet; the instance method runs when one does.

```java
package com.example.shop.ordering;

import com.example.shop.ordering.api.ShipOrder;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.Stateful;

@Stateful
@Consumer(name = "carrier-statistics")
public record CarrierStatistics(@EntityId @Association String carrier, long shipments) {
    @HandleEvent
    static CarrierStatistics first(ShipOrder event) {
        return new CarrierStatistics(event.carrier(), 1);
    }

    @HandleEvent
    CarrierStatistics next(ShipOrder event) {
        return new CarrierStatistics(carrier, shipments + 1);
    }
}
```

Read it with `Fluxzero.search(CarrierStatistics.class)`.

## Web endpoint

```java
package com.example.shop.ordering;

import com.example.shop.ordering.api.FindOrders;
import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.ordering.api.ShipOrder;
import com.example.shop.ordering.api.ShipmentId;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderDetails;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.Path;
import io.fluxzero.sdk.web.PathParam;
import io.fluxzero.sdk.web.QueryParam;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Path("/api/orders")
class OrderEndpoint {
    @HandlePost
    OrderId place(OrderDetails details) {
        OrderId orderId = Fluxzero.generateId(OrderId.class);
        Fluxzero.sendCommandAndWait(new PlaceOrder(orderId, details));
        return orderId;
    }

    @HandlePost("{orderId}/shipments")
    ShipmentId ship(@PathParam OrderId orderId, @QueryParam String carrier) {
        ShipmentId shipmentId = Fluxzero.generateId(ShipmentId.class);
        Fluxzero.sendCommandAndWait(new ShipOrder(shipmentId, orderId, carrier));
        return shipmentId;
    }

    @HandleGet
    List<Order> find(@QueryParam OrderStatus status) {
        return Fluxzero.queryAndWait(new FindOrders(status, 50));
    }
}
```

## Tests

Every test is given, when, expect on a `TestFixture`. The `...ByUser` variants set the sender; the starter app's
user provider must be able to resolve it.

Commands, deadlines, roles and queries:

```java
package com.example.shop.ordering;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.ExpireOrder;
import com.example.shop.ordering.api.FindOrders;
import com.example.shop.ordering.api.MarkOrderPaid;
import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.ordering.api.ShipOrder;
import com.example.shop.ordering.api.ShipmentId;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderDetails;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

class OrderTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);
    final Sender manager = new Sender(new UserId("manager"), Role.MANAGER);
    final OrderId orderId = new OrderId("order");
    final PlaceOrder placeOrder = new PlaceOrder(orderId, new OrderDetails("Main Street 1", BigDecimal.TEN));
    final ShipOrder shipOrder = new ShipOrder(new ShipmentId("shipment"), orderId, "postal");

    final TestFixture fixture = TestFixture.create();

    @Test
    void unpaidOrderCannotBeShipped() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenCommandByUser(manager, shipOrder)
                .expectExceptionalResult(IllegalCommandException.class);
    }

    @Test
    void paidOrderCanBeShipped() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .givenCommands(new MarkOrderPaid(orderId))
                .whenCommandByUser(manager, shipOrder)
                .expectEvents(shipOrder);
    }

    @Test
    void unpaidOrderExpires() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenTimeElapses(Duration.ofMinutes(30))
                .expectEvents(new ExpireOrder(orderId));
    }

    @Test
    void paymentCancelsTheDeadline() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenCommand(new MarkOrderPaid(orderId))
                .expectOnlyActiveScheduledCommands();
    }

    @Test
    void onlyCustomersPlaceOrders() {
        fixture.whenCommandByUser(manager, placeOrder)
                .expectExceptionalResult(UnauthorizedException.class);
    }

    @Test
    void customersFindOnlyTheirOwnOrders() {
        Sender otherCustomer = new Sender(new UserId("other"), Role.CUSTOMER);
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenQueryByUser(otherCustomer, new FindOrders(null, 10))
                .expectResult(List.of());
    }

    @Test
    void managersFindAllOrders() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenQueryByUser(manager, new FindOrders(null, 10))
                .expectResult((List<Order> orders) -> orders.size() == 1);
    }
}
```

Endpoints. Register the endpoint class in the fixture and call it by path:

```java
package com.example.shop.ordering;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.MarkOrderPaid;
import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.ordering.api.ShipOrder;
import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderDetails;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

class OrderEndpointTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);
    final Sender manager = new Sender(new UserId("manager"), Role.MANAGER);
    final OrderId orderId = new OrderId("order");
    final OrderDetails details = new OrderDetails("Main Street 1", BigDecimal.TEN);

    final TestFixture fixture = TestFixture.create(new OrderEndpoint());

    @Test
    void placeOrder() {
        fixture.whenPostByUser(customer, "/api/orders", details)
                .expectEvents(PlaceOrder.class);
    }

    @Test
    void shipOrder() {
        fixture.givenCommandsByUser(customer, new PlaceOrder(orderId, details))
                .givenCommands(new MarkOrderPaid(orderId))
                .whenPostByUser(manager, "/api/orders/order/shipments?carrier=postal", null)
                .expectEvents(ShipOrder.class);
    }

    @Test
    void findPaidOrders() {
        fixture.givenCommandsByUser(customer, new PlaceOrder(orderId, details))
                .givenCommands(new MarkOrderPaid(orderId))
                .whenGetByUser(customer, "/api/orders?status=PAID")
                .expectResult((List<Order> orders) -> orders.size() == 1);
    }
}
```

A stateful handler and an external API. Register the `@Stateful` class and a stub that answers the outgoing request;
`whenSearching` reads the stored instances:

```java
package com.example.shop.payments;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.MarkOrderPaid;
import com.example.shop.ordering.api.OrderId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.ordering.api.model.OrderDetails;
import com.example.shop.payments.api.PaymentReceived;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

class PaymentProcessTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);
    final OrderId orderId = new OrderId("order");
    final PlaceOrder placeOrder = new PlaceOrder(orderId, new OrderDetails("Main Street 1", BigDecimal.TEN));

    final TestFixture fixture = TestFixture.create(PaymentProcess.class, new PaymentProviderStub())
            .withProperty("payments.url", "https://payments.example/payments");

    @Test
    void placingAnOrderRequestsPayment() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenSearching(PaymentProcess.class, search -> search)
                .expectResult(List.of(new PaymentProcess(orderId, "payment-1")));
    }

    @Test
    void receivedPaymentMarksTheOrderPaid() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .whenEvent(new PaymentReceived("payment-1"))
                .expectEvents(new MarkOrderPaid(orderId));
    }

    @Test
    void processEndsWhenTheOrderExpires() {
        fixture.givenCommandsByUser(customer, placeOrder)
                .givenElapsedTime(Duration.ofMinutes(30))
                .whenSearching(PaymentProcess.class, search -> search)
                .expectResult(List.of());
    }

    static class PaymentProviderStub {
        @HandlePost("https://payments.example/payments")
        WebResponse requestPayment() {
            return WebResponse.builder().status(201).contentType("text/plain").payload("payment-1").build();
        }
    }
}
```
