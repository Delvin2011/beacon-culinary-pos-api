package com.optimumscs.pos.orders;

import com.optimumscs.pos.menu.Station;

/** Another station's progress on an order, shown on a station display (otherStations). */
public record StationStatusDto(Station station, OrderStatus status) {
}
