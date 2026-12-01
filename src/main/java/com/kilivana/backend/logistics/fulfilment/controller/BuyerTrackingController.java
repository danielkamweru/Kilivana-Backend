package com.kilivana.backend.logistics.fulfilment.controller;

import com.kilivana.backend.common.dto.ApiResponse;
import com.kilivana.backend.logistics.dto.BuyerDeliverySummaryResponse;
import com.kilivana.backend.logistics.service.LogisticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Buyer-facing order tracking: shows one order with its delivery jobs.
 */
@Tag(name = "Buyer Tracking", description = "Buyer order tracking with delivery job details")
@RestController
@RequestMapping("/api/v1/orders")
@RequiredArgsConstructor
public class BuyerTrackingController {

    private final LogisticsService logisticsService;

    @Operation(summary = "Get order tracking", description = "Returns order tracking details: overall status, delivery jobs and driver info.")
    @GetMapping("/{orderId}/tracking")
    @PreAuthorize("@resourceAuthorization.order(#orderId)")
    public ResponseEntity<ApiResponse<BuyerDeliverySummaryResponse>> getTracking(@PathVariable Long orderId) {
        return ResponseEntity.ok(ApiResponse.success(
                logisticsService.getBuyerDeliverySummary(orderId)));
    }
}