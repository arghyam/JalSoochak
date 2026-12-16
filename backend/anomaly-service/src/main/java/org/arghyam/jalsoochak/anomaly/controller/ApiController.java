package org.arghyam.jalsoochak.anomaly.controller;

import org.arghyam.jalsoochak.anomaly.dto.SampleDTO;
import org.arghyam.jalsoochak.anomaly.service.BusinessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Slf4j
public class ApiController {

    private final BusinessService businessService;

    @GetMapping("/anomalies")
    public ResponseEntity<List<SampleDTO>> getAllAnomalies() {
        log.info("GET /api/v1/anomalies called");
        return ResponseEntity.ok(businessService.getAllAnomalies());
    }
}
