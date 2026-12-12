package com.dpl.navnotam.ais;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Ships heard from the local AIS receiver, for anyone signed in. */
@RestController
public class AisController {

    private final AisService ais;

    public AisController(AisService ais) {
        this.ais = ais;
    }

    @GetMapping("/api/ais")
    public Map<String, Object> ships() {
        return ais.snapshot();
    }
}
