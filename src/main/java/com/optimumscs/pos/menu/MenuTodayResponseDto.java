package com.optimumscs.pos.menu;

import lombok.Data;

import java.util.List;

@Data
public class MenuTodayResponseDto {
    private List<DailyMealOptionDto> options;
    private List<DailyComponentStockDto> availableExtras;
}
