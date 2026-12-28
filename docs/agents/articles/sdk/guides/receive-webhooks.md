# Receive webhooks

This guide shows how to receive a call from another system. The example is a payment provider, PSP for short, that
reports that a payment is confirmed.

## 1. Publish the webhook as an event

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

1. Open the endpoint with `@NoUserRequired`; see `/docs/sdk/manuals/authorization`.
2. Take the body as a `String` and check the signature over that text. Write `Signatures.matches` as the other system
   documents it.
3. Keep the secret in a property; see `/docs/sdk/manuals/configuration`.
4. Publish what the other system said as an event. Do not look for a Model here.

If the webhook contains the ID of a Model, skip step 2 and send the command from the endpoint; see "Webhooks" in
`/docs/sdk/deep-dives/web`.

## 2. Match the event to a `@Stateful` process

The other system knows its own reference, not the ID of the Model. Let a process keep both:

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

1. Start the process when the payment is requested, and store the reference that the other system returns.
2. Put `@Association` on that field, with the same name as in `PspPaymentConfirmed(String pspReference)`.
3. Return `null` when the process is done. A second delivery then finds no process and does nothing.

If the payment can also fail or take too long, add those cases as in `/docs/sdk/manuals/stateful`.

## 3. Test the webhook

Send the request without a user, as the other system does. `body` is the text that the other system sends, and
`validSignature` its signature:

```java
final TestFixture fixture = TestFixture.create(new PspWebhook(), PaymentProcess.class)
        .withProperty("psp.webhook.secret", "secret")
        .givenCommands("/payments/request-payment.json");

WebRequest webhook(String signature) {
    return WebRequest.post("/webhooks/psp").payload(body).header("X-Signature", signature).build();
}

@Test
void aWebhookConfirmsThePayment() {
    fixture.whenWebRequestByUser(null, webhook(validSignature))
            .expectEvents(ConfirmPayment.class);
}

@Test
void aSecondDeliveryDoesNothing() {
    fixture.givenWebRequest(webhook(validSignature))
            .whenWebRequestByUser(null, webhook(validSignature))
            .expectNoCommands()
            .expectNoErrors();
}

@Test
void aWrongSignatureIsRefused() {
    fixture.whenWebRequestByUser(null, webhook("wrong"))
            .expectWebResponse(response -> response.getStatus() == 401);
}
```

## See also

- `/docs/sdk/manuals/web`: endpoints.
- `/docs/sdk/deep-dives/web`: webhooks with a Model ID, repeated deliveries and failures.
- `/docs/sdk/manuals/stateful`: processes.
