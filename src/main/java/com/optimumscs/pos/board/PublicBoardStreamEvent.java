package com.optimumscs.pos.board;

import com.optimumscs.pos.orders.OrderEventType;
import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class PublicBoardStreamEvent {
    private OrderEventType eventType;
    private PublicOrderDto order;
}
