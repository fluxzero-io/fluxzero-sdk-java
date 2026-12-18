# Receive webhooks

A webhook is a web endpoint that another system calls. It differs from an endpoint for the application's own
screens in three ways: there is no signed-in user, the caller proves itself with a signature over the body, and
the caller sends the same delivery again when it gets no success status.

## 1. An open endpoint that takes the raw body

```java
public class PaymentWebhook {
    @HandlePost("/webhooks/payments")
    @NoUserRequired
    void handle(String body, @HeaderParam("X-Signature") String signature) {
        if (!Signatures.matches(body, signature, ApplicationProperties.getProperty("payments.webhook.secret"))) {
            throw new UnauthenticatedException("Invalid signature");
        }
        PaymentEvent event = JsonUtils.fromJson(body, PaymentEvent.class);
        Fluxzero.sendCommandAndWait(new Message(
                new MarkInvoicePaid(new InvoiceId(event.invoiceId()), event.paymentId())).addUser(Sender.system));
    }
}
```

- `@NoUserRequired` opens this one method in a package with `@RequiresUser`.
- A `String body` parameter is the body exactly as it was sent, with its spaces. Check the signature over that
  text, not over an object made from it. `Signatures.matches` is the application's own check, written as the
  other system documents it.
- A wrong or missing signature gives the caller a 401.
- The secret is a property; see `/docs/sdk/manuals/configuration`.

## 2. Send a command as the system user

The request has no user, so a command sent from this endpoint has no sender either, and a command that requires a
user is refused. Give the system user with the command, as above. Do not open the command with `@NoUserRequired`.

Wait for the command with `sendCommandAndWait`. A failure then reaches the caller as an error status, and the
caller delivers again later.

## 3. Accept a delivery that comes twice

```java
public record MarkInvoicePaid(@NotNull InvoiceId invoiceId, @NotBlank String paymentId) {
    @Apply
    Invoice apply(Invoice invoice) {
        return paymentId.equals(invoice.paymentId()) ? invoice : invoice.withPaymentId(paymentId);
    }
}
```

A command that returns the Model unchanged publishes no event, and the caller gets a success status. Do not
refuse the second delivery with a rule: the caller would keep sending it.

## 4. Test it

```java
fixture.givenCommands("/invoicing/create-invoice.json")
        .whenWebRequestByUser(null, signedRequest)
        .expectEvents(MarkInvoicePaid.class);

fixture.givenCommands("/invoicing/create-invoice.json")
        .givenWebRequest(signedRequest)
        .whenWebRequestByUser(null, signedRequest)
        .expectNoEvents().expectNoErrors();

fixture.whenWebRequestByUser(null, requestWithWrongSignature)
        .expectWebResponse(response -> response.getStatus() == 401);
```

Build the request with `WebRequest.post("/webhooks/payments").payload(body).header("X-Signature", ...).build()`,
with the body as a string, and set the secret with `fixture.withProperty("payments.webhook.secret", ...)`. Send
without a user, as the other system does: a web request without `ByUser` is sent as the system user and hides a
command that is sent without one.

## Keep in mind

- An unknown invoice gives the caller a 404, so it delivers again later. That fits when the other system can be
  ahead of the application.
- A failure in an event handler of the command does not reach the caller; only the command itself does.

Endpoints in general: `/docs/sdk/manuals/web`. Who sends what: `/docs/sdk/manuals/users`.
