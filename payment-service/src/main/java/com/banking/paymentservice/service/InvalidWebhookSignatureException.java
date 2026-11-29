package com.banking.paymentservice.service;

/** The Stripe-Signature header did not verify against the webhook secret - the request is not from Stripe. */
public class InvalidWebhookSignatureException extends RuntimeException {
    public InvalidWebhookSignatureException(String message, Throwable cause) {
        super(message, cause);
    }
}
