package com.optimumscs.pos.orders;

import com.optimumscs.pos.menu.Station;
import com.optimumscs.pos.users.UserRefDto;

import java.time.Instant;

/** One station's part of an order on order reads (stations[]). updatedBy is null until someone
 * moves it on. */
public record OrderStationDto(Station station, OrderStatus status, Instant updatedAt, UserRefDto updatedBy) {
}
