package com.tourledger.notification.adapter.in.scheduler;

import com.tourledger.notification.application.port.in.DispatchNotificationsUseCase;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class DispatchScheduler {

    private final DispatchNotificationsUseCase dispatcher;

    DispatchScheduler(DispatchNotificationsUseCase dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Scheduled(fixedDelayString = "${tourledger.notification.dispatch-interval:PT1S}")
    void dispatch() {
        dispatcher.dispatchDue();
    }
}
