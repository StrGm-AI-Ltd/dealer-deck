package com.strgmai.dealer.controller;

import static java.time.Instant.now;

import com.strgmai.dealer.api.model.DealerState;
import com.strgmai.dealer.api.model.ModelList;
import com.strgmai.dealer.api.server.MetricsApi;
import com.strgmai.dealer.api.server.ModelsApi;
import com.strgmai.dealer.mapper.DealerApiMapper;
import com.strgmai.dealer.service.ModelService;
import com.strgmai.dealer.service.StateService;
import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** Implements the interfaces generated from the DEALER OpenAPI document (D99, D102). */
@RestController
public class DealerApiController implements ModelsApi, MetricsApi {
    private final ModelService modelService;
    private final StateService stateService;
    // every model's `created`: DEALER's start time, because no model has a creation date of its own. This controller
    // is created once, at startup
    private final Instant startedAt = now();

    public DealerApiController(final ModelService modelService, final StateService stateService) {
        this.modelService = modelService;
        this.stateService = stateService;
    }

    @Override
    public ResponseEntity<ModelList> listModels() {
        return ResponseEntity.ok(DealerApiMapper.modelList(modelService.models(), startedAt));
    }

    @Override
    public ResponseEntity<DealerState> getDealerState() {
        return ResponseEntity.ok(DealerApiMapper.dealerState(stateService.state()));
    }
}
