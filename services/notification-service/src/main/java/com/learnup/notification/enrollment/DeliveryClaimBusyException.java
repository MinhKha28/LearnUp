package com.learnup.notification.enrollment;

/** A live foreign owner needs a lease-aware Kafka retry, never a successful acknowledgement. */
public class DeliveryClaimBusyException extends DependencyUnavailableException {
    public DeliveryClaimBusyException() {
        super("DELIVERY_CLAIMED");
    }
}
