package com.kilivana.backend.finance.controller;

import com.kilivana.backend.finance.service.MpesaB2CService;
import com.kilivana.backend.finance.service.SellerPayoutService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * M-Pesa B2C callback endpoints for seller payouts.
 * These endpoints are public (no auth) as they are called by Safaricom.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/payments/b2c")
@RequiredArgsConstructor
public class B2CCallbackController {

    private final MpesaB2CService b2cService;
    private final SellerPayoutService payoutService;

    /**
     * B2C Result callback - called when B2C payment completes (success or failure).
     */
    @PostMapping("/callback")
    public ResponseEntity<Map<String, String>> b2cResultCallback(@RequestBody Map<String, Object> callback) {
        log.info("Received B2C result callback");

        try {
            b2cService.processB2CCallback(callback);
            processPayoutResult(callback);
            // Daraja expects its acknowledgement directly, not the application's
            // normal ApiResponse envelope.
            return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Accepted"));
        } catch (Exception e) {
            log.error("Error processing B2C callback: {}", e.getMessage(), e);
            return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Accepted"));
        }
    }

    /**
     * B2C Queue timeout callback - called when B2C request times out in Safaricom queue.
     */
    @PostMapping("/queue-timeout")
    public ResponseEntity<Map<String, String>> b2cQueueTimeoutCallback(@RequestBody Map<String, Object> callback) {
        log.info("Received B2C queue timeout callback");

        try {
            b2cService.processB2CQueueCallback(callback);
            processPayoutResult(callback);
            return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Accepted"));
        } catch (Exception e) {
            log.error("Error processing B2C queue callback: {}", e.getMessage(), e);
            return ResponseEntity.ok(Map.of("ResultCode", "0", "ResultDesc", "Accepted"));
        }
    }

    @SuppressWarnings("unchecked")
    private void processPayoutResult(Map<String, Object> callback) {
        Object resultValue = callback.get("Result");
        if (!(resultValue instanceof Map<?, ?> rawResult)) {
            throw new IllegalArgumentException("B2C callback is missing Result");
        }

        Map<String, Object> result = (Map<String, Object>) rawResult;
        String conversationId = stringValue(result.get("ConversationID"));
        Integer resultCode = integerValue(result.get("ResultCode"));
        if (conversationId == null || resultCode == null) {
            throw new IllegalArgumentException("B2C callback is missing ConversationID or ResultCode");
        }

        payoutService.processB2CCallback(
                conversationId,
                resultCode,
                stringValue(result.get("ResultDesc")),
                mpesaReceiptNumber(result),
                1L
        );
    }

    @SuppressWarnings("unchecked")
    private String mpesaReceiptNumber(Map<String, Object> result) {
        Object parametersValue = result.get("ResultParameters");
        if (!(parametersValue instanceof Map<?, ?> rawParameters)) {
            return null;
        }
        Object itemsValue = ((Map<String, Object>) rawParameters).get("ResultParameter");
        if (!(itemsValue instanceof List<?> items)) {
            return null;
        }
        for (Object itemValue : items) {
            if (itemValue instanceof Map<?, ?> rawItem) {
                Map<String, Object> item = (Map<String, Object>) rawItem;
                if ("MpesaReceiptNumber".equals(stringValue(item.get("Key")))) {
                    return stringValue(item.get("Value"));
                }
            }
        }
        return null;
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Integer integerValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? null : Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
