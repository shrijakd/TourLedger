package com.tourledger.payment.adapter.out.psp;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Chaos switches for demos and tests. Never deploy the simulator outside dev/test. */
@RestController
@RequestMapping("/api/v1/admin/psp-simulation")
@Tag(name = "PSP simulator", description = "Fault injection for the simulated payment provider")
class PspSimulationController {

    private final PspSimulation simulation;

    PspSimulationController(PspSimulation simulation) {
        this.simulation = simulation;
    }

    @GetMapping
    PspSimulation.Settings get() {
        return simulation.current();
    }

    @PutMapping
    @Operation(summary = "Set error rate, lost-response rate and latency (e.g. {\"errorRate\":0,"
            + "\"lostResponseRate\":0.5,\"latency\":\"PT0.2S\"})")
    PspSimulation.Settings put(@RequestBody PspSimulation.Settings settings) {
        simulation.update(settings);
        return settings;
    }
}
