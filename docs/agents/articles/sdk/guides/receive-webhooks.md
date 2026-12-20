# Receive webhooks

This guide shows how to receive a call from another system, such as a payment provider that reports a payment.
Use it when another system calls the application at a URL that you give it.

Such an endpoint differs from one for the application's own screens: there is no signed-in user, the caller
proves itself with a signature over the body, and the caller uses its own identifiers and may deliver the same
thing twice. The steps below build the endpoint, link the caller's identifier to the application's own, and test
both. The example is a payment provider, PSP for short, that confirms a payment.

## 1. An open endpoint that publishes what the other system says

```java
public class PspWebhook {
    @HandlePost("/webhooks/psp")
    @NoUserRequired
    void handle(String body, @HeaderParam("X-Signature") String signature) {
        if (!Signatures.matches(body, signature, ApplicationProperties.getProperty("psp.webhook.secret"))) {
            throw new UnauthenticatedException("Invalid signature");
        }
        PspNotification notification = JsonUtils.fromJson(body, PspNotification.class);
        Fluxzero.publishEvent(new PspPaymentConfirmed(notification.reference()));
    }
}
```

- `@NoUserRequired` opens this one method in a package with `@RequiresUser`.
- A `String body` parameter is the body exactly as it was sent, with its spaces. Check the signature over that
  text, not over an object made from it. `Signatures.matches` is the application's own check, written as the
  other system documents it.
- A wrong or missing signature gives the caller a 401.
- The secret is a property; see `/docs/sdk/manuals/configuration`.

The endpoint only records the fact, as an event in the words of the other system. It does not look for the Model
that the fact is about.

## 2. A process that knows both identifiers

The other system names its own reference, not the ID of a Model. A `@Stateful` process that started the work at
the other system holds both, and turns the event into a command:

```java
@Stateful
public record PaymentProcess(@EntityId PaymentId paymentId, @Association String pspReference) {
    @HandleEvent
    static PaymentProcess on(RequestPayment event) {
        String pspReference = Fluxzero.sendCommandAndWait(new CreatePspPayment(event.paymentId(), event.amount()));
        return new PaymentProcess(event.paymentId(), pspReference);
    }

    @HandleEvent
    PaymentProcess on(PspPaymentConfirmed event) {
        Fluxzero.sendCommandAndWait(new ConfirmPayment(paymentId));
        return null;
    }
}
```

The static method starts a process when a payment is requested: it creates the payment at the other system and
stores the reference that comes back. `@Association` on that field lets `PspPaymentConfirmed(String pspReference)`
reach this instance. The whole process, with its failure and its timeout, is in `/docs/sdk/manuals/stateful`. The
command is sent from an event handler, so it has the system user as its sender.

Wait for the command. When it fails, the method fails and the process is not deleted, so the confirmation is not
lost: a later delivery reaches the process again. The caller has had its success status by then and does not know
of the failure; see `/docs/sdk/manuals/errors` for repairing it.

## 3. A delivery that comes twice

Nothing to build. The process returns `null` after the confirmation is handled and is deleted, so a second one
reaches no instance: no command, no error, and the caller gets a success status again. The same holds for a reference
that no process knows.

## 4. Test it

```java
TestFixture.create(new PspWebhook(), PaymentProcess.class)
        .withProperty("psp.webhook.secret", "secret")
        .givenCommands("/payments/request-payment.json")
        .whenWebRequestByUser(null, signedRequest)
        .expectCommands(ConfirmPayment.class);

fixture.givenCommands("/payments/request-payment.json")
        .givenWebRequest(signedRequest)
        .whenWebRequestByUser(null, signedRequest)
        .expectNoCommands().expectNoErrors();

fixture.whenWebRequestByUser(null, requestWithWrongSignature)
        .expectWebResponse(response -> response.getStatus() == 401);
```

Build the request with `WebRequest.post("/webhooks/psp").payload(body).header("X-Signature", ...).build()`, with
the body as a string. Send it without a user, as the other system does.

## When the other system names the ID of a Model

Then no process is needed, and the endpoint sends the command itself:

```java
Fluxzero.sendCommandAndWait(new Message(new MarkInvoicePaid(invoiceId, reference)).addUser(Sender.system));
```

- The request has no user, so the command would have no sender and a command that requires a user is refused.
  Give the system user with it. Do not open the command with `@NoUserRequired`.
- With `sendCommandAndWait` a failure reaches the caller as an error status, such as a 404 for an unknown
  invoice, and the caller delivers again later.
- A second delivery needs no check. An `@Apply` that gives the same state again, such as
  `invoice.withPaymentId(reference)`, changes nothing and publishes no event. Do not refuse it with a rule: the
  caller would keep sending it.

## See also

- `/docs/sdk/manuals/web`: endpoints in general.
- `/docs/sdk/manuals/stateful`: a process that waits for another system.
- `/docs/sdk/manuals/users`: who the sender of a message is.
