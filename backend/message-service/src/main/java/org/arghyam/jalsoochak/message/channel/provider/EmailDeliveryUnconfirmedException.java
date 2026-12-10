package org.arghyam.jalsoochak.message.channel.provider;

/**
 * An {@link EmailSender} gave up waiting for the provider's answer, so the provider may or may not hold
 * the message. Unlike a plain failure, it must not be read as "not sent": the provider can still deliver
 * it, and its delivery reports can still settle the ledger row.
 */
public class EmailDeliveryUnconfirmedException extends RuntimeException {

    public EmailDeliveryUnconfirmedException(String message, Throwable cause) {
        super(message, cause);
    }
}
