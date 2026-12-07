package com.tourledger.supplier.adapter.in.web;

import com.tourledger.supplier.application.port.in.InventoryUseCases;
import com.tourledger.supplier.domain.model.Inventory;
import com.tourledger.supplier.domain.model.InventoryKey;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/v1/inventory/{supplierId}/{productCode}/{serviceDate}")
@Tag(name = "Inventory", description = "Allotment administration (demo / load-test seeding)")
class InventoryController {

    private final InventoryUseCases inventory;

    InventoryController(InventoryUseCases inventory) {
        this.inventory = inventory;
    }

    @PutMapping
    InventoryResponse setCapacity(@PathVariable String supplierId, @PathVariable String productCode,
                                  @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDate,
                                  @Valid @RequestBody CapacityRequest request) {
        return InventoryResponse.from(inventory.setCapacity(new InventoryKey(supplierId, productCode, serviceDate),
                request.supplierType(), request.capacity()));
    }

    @GetMapping
    InventoryResponse get(@PathVariable String supplierId, @PathVariable String productCode,
                          @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDate) {
        return inventory.find(new InventoryKey(supplierId, productCode, serviceDate))
                .map(InventoryResponse::from)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no allotment"));
    }

    record CapacityRequest(@NotBlank String supplierType, @PositiveOrZero int capacity) {
    }

    record InventoryResponse(String supplierId, String productCode, LocalDate serviceDate, String supplierType,
                             int capacity, int held, int confirmed, int available, long version) {
        static InventoryResponse from(Inventory i) {
            return new InventoryResponse(i.key().supplierId(), i.key().productCode(), i.key().serviceDate(),
                    i.supplierType(), i.capacity(), i.held(), i.confirmed(), i.available(), i.version());
        }
    }
}
