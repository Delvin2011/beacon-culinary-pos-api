package com.optimumscs.pos.inventory;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

@Data
@AllArgsConstructor
public class WasteListResponseDto {
    private List<WasteEntryListItemDto> entries;
}
