package com.tourledger.supplier.adapter.in.web;

import com.tourledger.supplier.adapter.in.web.simulation.FaultInjector;
import com.tourledger.supplier.adapter.in.web.simulation.SimulationSettings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Runtime switch for fault injection, used by chaos and load tests. Never exposed through the gateway. */
@RestController
@RequestMapping("/api/v1/admin/simulation")
@Tag(name = "Simulation", description = "Fault injection (latency, outages, slow and lost responses)")
class SimulationController {

    private final FaultInjector faults;

    SimulationController(FaultInjector faults) {
        this.faults = faults;
    }

    @GetMapping
    SimulationSettings get() {
        return faults.settings();
    }

    @PutMapping
    @Operation(summary = "Replace the fault-injection settings")
    SimulationSettings replace(@RequestBody SimulationSettings settings) {
        faults.replace(new SimulationSettings(settings.defaults(), settings.types(), settings.slowResponse()));
        return faults.settings();
    }
}
