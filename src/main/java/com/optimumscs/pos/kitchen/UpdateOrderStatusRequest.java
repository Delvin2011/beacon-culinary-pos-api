package com.optimumscs.pos.kitchen;

import com.optimumscs.pos.orders.OrderStatus;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class UpdateOrderStatusRequest {
    @NotNull(message = "status is required")
    private OrderStatus status;
}
