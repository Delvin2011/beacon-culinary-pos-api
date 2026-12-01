package com.optimumscs.pos.imports;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * T3-4: CSV import in the customer's back office (docs/2026-12-01-csv-import.md). ADMIN only, through the /admin/**
 * rule in AdminSecurityRules, at the customer's own address like every back-office call (bearer token; the back
 * office has no CSRF cookie to protect). {type} is locations, meal-periods, stock-items, menu-items, recipes or staff.
 */
@RestController
@RequestMapping("/admin/imports")
public class ImportController {
    private final ImportService service;

    public ImportController(ImportService service) {
        this.service = service;
    }

    /** The template: UTF-8 with a byte order mark, so Excel opens it with accents intact. */
    @GetMapping("/{type}/template")
    public ResponseEntity<byte[]> template(@PathVariable String type) {
        return service.template(type)
                .map(csv -> ResponseEntity.ok()
                        .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                        .header(HttpHeaders.CONTENT_DISPOSITION,
                                ContentDisposition.attachment().filename(type + "-template.csv").build().toString())
                        .body(("﻿" + csv).getBytes(StandardCharsets.UTF_8)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** Checks the file and says what an apply would do; nothing is saved. 200 with the errors, if any. */
    @PostMapping(value = "/{type}/validate", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImportService.Response> validate(@PathVariable String type,
                                                           @RequestParam(value = "file", required = false) MultipartFile file) {
        if (!service.knows(type)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(service.run(type, bytes(file), false));
    }

    /**
     * Saves the file, all or nothing: 200 when saved, 400 with every error when not. A staff file's response carries
     * each new person's set-up link once, so it is never cached.
     */
    @PostMapping(value = "/{type}/apply", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImportService.Response> apply(@PathVariable String type,
                                                        @RequestParam(value = "file", required = false) MultipartFile file) {
        if (!service.knows(type)) {
            return ResponseEntity.notFound().build();
        }
        var response = service.run(type, bytes(file), true);
        return ResponseEntity.status(response.applied() ? HttpStatus.OK : HttpStatus.BAD_REQUEST)
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    private static byte[] bytes(MultipartFile file) {
        try {
            return file == null ? null : file.getBytes();
        } catch (IOException e) {
            return null;
        }
    }
}
