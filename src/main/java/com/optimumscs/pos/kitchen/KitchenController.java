package com.optimumscs.pos.kitchen;

import com.optimumscs.pos.common.ErrorDto;
import com.optimumscs.pos.orders.OrderNotFoundException;
import com.optimumscs.pos.orders.OrderSummaryDto;
import com.optimumscs.pos.orders.StationTransitionException;
import jakarta.validation.Valid;
import lombok.AllArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@AllArgsConstructor
@RestController
@RequestMapping("/kitchen/orders")
public class KitchenController {
    private final KitchenService kitchenService;

    @GetMapping
    public List<OrderSummaryDto> getActiveOrders() {
        return kitchenService.getActiveOrders();
    }

    @PatchMapping("/{id}/status")
    public OrderSummaryDto updateStatus(@PathVariable Long id, @Valid @RequestBody UpdateOrderStatusRequest request) {
        return kitchenService.updateStatus(id, request.getStatus());
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return kitchenService.subscribe();
    }

    @ExceptionHandler(OrderNotFoundException.class)
    public ResponseEntity<Void> handleOrderNotFound() {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(StationTransitionException.class)
    public ResponseEntity<ErrorDto> handleInvalidTransition(StationTransitionException ex) {
        return ResponseEntity.badRequest().body(new ErrorDto(ex.getMessage()));
    }
}
