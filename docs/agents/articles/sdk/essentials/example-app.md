# Example application

One application that uses the standard constructs from `/docs/sdk/essentials` together. Copy the shape of these
classes. In Kotlin, use data classes with `copy(...)` and the same annotations; see
`/docs/sdk/entities/kotlin-models`.

A shop with two domains. `ordering` owns orders and shipments. `payments` connects an order to an external payment
provider. `Sender`, `Role` and `@RequiresRole` come from the starter app.

## Packages

One package per domain. What other domains and the frontend may use is in `api`; everything else stays in the domain
package.

```text
com.example.shop
├── authentication        Sender, Role, @RequiresRole, UserId
├── ordering
│   ├── api               commands, queries, typed IDs, OrderErrors
│   │   └── model         Models and their value records
│   ├── OrderEndpoint     handlers, stateful handlers and endpoints
│   ├── OrderNotifications
│   ├── CustomerNotifier
│   └── CarrierStatistics
└── payments
    ├── api
    └── PaymentProcess
```

Tests are in the package of what they test. Their JSON files are under `src/test/resources`, in a folder per domain,
such as `/ordering/place-order.json`.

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

import io.fluxzero.common.Decimal;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record OrderDetails(@NotBlank String deliveryAddress, @NotNull @Positive Decimal amount) {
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
                       @Parent(required = true, pathInParent = "shipments") OrderId orderId,
                       String carrier) {
}
```

## Commands that change a Model

Create: no current Model as parameter.

`UserId` is the application's ID class for users and carries `@SenderId`, so a `UserId` parameter receives the ID
of the sender. Rebuilding the Order from its events then never needs the user itself.

```java
package com.example.shop.ordering.api;

import com.example.shop.authentication.RequiresRole;
import com.example.shop.authentication.Role;
import com.example.shop.authentication.UserId;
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
    Order apply(UserId customerId, Instant timestamp) {
        return new Order(orderId, customerId, details, OrderStatus.AWAITING_PAYMENT,
                         timestamp.plus(Duration.ofMinutes(30)));
    }
}
```

A second `PlaceOrder` for the same `orderId` is rejected with `ModelErrors.ALREADY_EXISTS_EXCEPTION`, and an update
of a missing Model with `ModelErrors.NOT_FOUND_EXCEPTION`. Do not write an `@AssertLegal` for either.

Update: the current Model is a parameter. `@AssertLegal` refuses the command, one rule per method. The errors of a
domain are constants in one interface, so the rule and its test use the same value. Use a static method there when
the message needs a value.

```java
package com.example.shop.ordering.api;

import io.fluxzero.sdk.tracking.handling.IllegalCommandException;

public interface OrderErrors {
    IllegalCommandException notAwaitingPayment = new IllegalCommandException("This order is not awaiting payment"),
            notPaid = new IllegalCommandException("Only a paid order can be shipped");
}
```

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import jakarta.validation.constraints.NotNull;

public record MarkOrderPaid(@NotNull OrderId orderId) {
    @AssertLegal
    void assertAwaitingPayment(Order order) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            throw OrderErrors.notAwaitingPayment;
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
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

@RequiresRole(Role.MANAGER)
public record ShipOrder(@NotNull ShipmentId shipmentId, @NotNull OrderId orderId, @NotBlank String carrier) {
    @AssertLegal
    void assertPaid(Order order) {
        if (order.status() != OrderStatus.PAID) {
            throw OrderErrors.notPaid;
        }
    }

    @Apply
    Shipment apply() {
        return new Shipment(shipmentId, orderId, carrier);
    }
}
```

The deadline command checks the state too. Cancelling a deadline cannot recall a command that has already been
delivered; `@AssertLegal` refuses it when the order is no longer awaiting payment.

```java
package com.example.shop.ordering.api;

import com.example.shop.ordering.api.model.Order;
import com.example.shop.ordering.api.model.OrderStatus;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.modeling.AssertLegal;
import jakarta.validation.constraints.NotNull;

public record ExpireOrder(@NotNull OrderId orderId) {
    @AssertLegal
    void assertAwaitingPayment(Order order) {
        if (order.status() != OrderStatus.AWAITING_PAYMENT) {
            throw OrderErrors.notAwaitingPayment;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.EXPIRED);
    }
}
```

## Commands that do not change a Model

A command that does not change a Model is handled in a handler class. It is in the command log, and another
application could handle it instead.

```java
package com.example.shop.ordering.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record NotifyCustomer(@NotNull OrderId orderId, @NotBlank String message) {
}
```

```java
package com.example.shop.ordering;

import com.example.shop.ordering.api.NotifyCustomer;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.web.WebRequest;
import org.springframework.stereotype.Component;

@Component
class CustomerNotifier {
    @HandleCommand
    void handle(NotifyCustomer command) {
        var response = Fluxzero.sendWebRequestAndWait(
                WebRequest.post(ApplicationProperties.requireProperty("notifications.url"))
                        .contentType("application/json")
                        .body(command)
                        .build());
        if (response.getStatus() >= 300) {
            throw new IllegalStateException("Notification service returned HTTP " + response.getStatus());
        }
    }
}
```

Only a command that merely carries one web request handles itself. It is handled in the sending instance and is not
in the command log.

```java
package com.example.shop.payments.api;

import com.example.shop.ordering.api.OrderId;
import io.fluxzero.common.Decimal;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.web.WebRequest;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record RequestPayment(@NotNull OrderId orderId, @NotNull @Positive Decimal amount)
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

Every test is given, when, expect on a `TestFixture`. Commands, events, results and request bodies are JSON files:
a string that ends in `.json` is loaded as a resource. The path starts with `/`, so it does not depend on the package
of the test class. Only a small query is created with its
constructor, and an expected error is the constant from the errors interface. The `...ByUser` variants set the
sender; the starter app's user provider must be able to resolve it.

`@class` names the type by its simple name; the starter app registers the types of the application for that. A file that differs from another in a few fields extends it with `@extends` and states only
those fields; nested objects are merged.

`/ordering/place-order.json`:

```json
{
  "@class": "PlaceOrder",
  "orderId": "order",
  "details": {
    "deliveryAddress": "Main Street 1",
    "amount": 10
  }
}
```

`/ordering/place-order-without-address.json`:

```json
{
  "@extends": "/ordering/place-order.json",
  "details": {
    "deliveryAddress": ""
  }
}
```

`/ordering/orders.json`, an expected result. The fixture runs at a fixed time so that `paymentDueAt` is known:

```json
[
  {
    "@class": "Order",
    "orderId": "order",
    "customerId": "customer",
    "details": {
      "deliveryAddress": "Main Street 1",
      "amount": 10
    },
    "status": "AWAITING_PAYMENT",
    "paymentDueAt": "2026-01-01T12:30:00Z"
  }
]
```

The other files have the same shape: `mark-order-paid.json`, `ship-order.json`, `expire-order.json`,
`order-details.json`, and in `/payments` `payment-received.json` and `payment-processes.json`.

Commands, validation, deadlines, roles and queries:

```java
package com.example.shop.ordering;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.FindOrders;
import com.example.shop.ordering.api.OrderErrors;
import com.example.shop.ordering.api.model.Order;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

class OrderTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);
    final Sender manager = new Sender(new UserId("manager"), Role.MANAGER);

    final TestFixture fixture = TestFixture.create().atFixedTime(Instant.parse("2026-01-01T12:00:00Z"));

    @Test
    void orderNeedsADeliveryAddress() {
        fixture.whenCommandByUser(customer, "/ordering/place-order-without-address.json")
                .expectExceptionalResult(ValidationException.class);
    }

    @Test
    void orderCannotBePlacedTwice() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenCommandByUser(customer, "/ordering/place-order.json")
                .expectExceptionalResult(ModelErrors.ALREADY_EXISTS_EXCEPTION);
    }

    @Test
    void unpaidOrderCannotBeShipped() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenCommandByUser(manager, "/ordering/ship-order.json")
                .expectExceptionalResult(OrderErrors.notPaid);
    }

    @Test
    void anUnknownOrderCannotBeShipped() {
        fixture.whenCommandByUser(manager, "/ordering/ship-order.json")
                .expectExceptionalResult(ModelErrors.parentNotFound(Order.class));
    }

    @Test
    void aDeliveredExpiryCannotExpireAPaidOrder() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .givenCommands("/ordering/mark-order-paid.json")
                .whenCommand("/ordering/expire-order.json")
                .expectExceptionalResult(OrderErrors.notAwaitingPayment)
                .expectNoEvents();
    }

    @Test
    void paidOrderCanBeShipped() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .givenCommands("/ordering/mark-order-paid.json")
                .whenCommandByUser(manager, "/ordering/ship-order.json")
                .expectEvents("/ordering/ship-order.json");
    }

    @Test
    void unpaidOrderExpires() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenTimeElapses(Duration.ofMinutes(30))
                .expectEvents("/ordering/expire-order.json");
    }

    @Test
    void paymentCancelsTheDeadline() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenCommand("/ordering/mark-order-paid.json")
                .expectOnlyActiveScheduledCommands();
    }

    @Test
    void onlyCustomersPlaceOrders() {
        fixture.whenCommandByUser(manager, "/ordering/place-order.json")
                .expectExceptionalResult(UnauthorizedException.class);
    }

    @Test
    void customersFindOnlyTheirOwnOrders() {
        Sender otherCustomer = new Sender(new UserId("other"), Role.CUSTOMER);
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenQueryByUser(otherCustomer, new FindOrders(null, 10))
                .expectResult(List.of());
    }

    @Test
    void managersFindAllOrders() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenQueryByUser(manager, new FindOrders(null, 10))
                .expectResult("/ordering/orders.json");
    }
}
```

Endpoints. Register the endpoint class in the fixture and call it by path. The endpoint generates the shipment ID,
so that test expects the event by type:

```java
package com.example.shop.ordering;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import com.example.shop.ordering.api.PlaceOrder;
import com.example.shop.ordering.api.ShipOrder;
import com.example.shop.ordering.api.model.Order;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;

import java.util.List;

class OrderEndpointTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);
    final Sender manager = new Sender(new UserId("manager"), Role.MANAGER);

    final TestFixture fixture = TestFixture.create(new OrderEndpoint());

    @Test
    void placeOrder() {
        fixture.whenPostByUser(customer, "/api/orders", "/ordering/order-details.json")
                .expectEvents(PlaceOrder.class);
    }

    @Test
    void shipOrder() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .givenCommands("/ordering/mark-order-paid.json")
                .whenPostByUser(manager, "/api/orders/order/shipments?carrier=postal", null)
                .expectEvents(ShipOrder.class);
    }

    @Test
    void findPaidOrders() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .givenCommands("/ordering/mark-order-paid.json")
                .whenGetByUser(customer, "/api/orders?status=PAID")
                .expectResult((List<Order> orders) -> orders.size() == 1);
    }
}
```

A stateful handler and an external API. Register the `@Stateful` class and a stub that answers the outgoing request;
`whenSearching` reads the stored instances. A file of another domain is reached with a relative path:

```java
package com.example.shop.payments;

import com.example.shop.authentication.Role;
import com.example.shop.authentication.Sender;
import com.example.shop.authentication.UserId;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

class PaymentProcessTest {
    final Sender customer = new Sender(new UserId("customer"), Role.CUSTOMER);

    final TestFixture fixture = TestFixture.create(PaymentProcess.class, new PaymentProviderStub())
            .withProperty("payments.url", "https://payments.example/payments");

    @Test
    void placingAnOrderRequestsPayment() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenSearching(PaymentProcess.class, search -> search)
                .expectResult("/payments/payment-processes.json");
    }

    @Test
    void receivedPaymentMarksTheOrderPaid() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
                .whenEvent("/payments/payment-received.json")
                .expectEvents("/ordering/mark-order-paid.json");
    }

    @Test
    void processEndsWhenTheOrderExpires() {
        fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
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
