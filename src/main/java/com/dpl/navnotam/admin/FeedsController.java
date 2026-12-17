package com.dpl.navnotam.admin;

import com.dpl.navnotam.ais.AisService;
import com.dpl.navnotam.extract.Ocr;
import com.dpl.navnotam.inbox.InboxService;
import com.dpl.navnotam.navtex.NavtexReceiverService;
import com.dpl.navnotam.terrain.TerrainService;
import com.dpl.navnotam.weather.WeatherService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * For administrators: how the offline inputs are doing. NAVTEX and AIS receivers, the inbox folder, OCR, weather
 * files and terrain, as set in devices.ini and services.ini. Folder paths are shown to administrators only.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class FeedsController {

    private final NavtexReceiverService navtex;
    private final AisService ais;
    private final InboxService inbox;
    private final Ocr ocr;
    private final WeatherService weather;
    private final TerrainService terrain;

    public FeedsController(NavtexReceiverService navtex, AisService ais, InboxService inbox, Ocr ocr,
                           WeatherService weather, TerrainService terrain) {
        this.navtex = navtex;
        this.ais = ais;
        this.inbox = inbox;
        this.ocr = ocr;
        this.weather = weather;
        this.terrain = terrain;
    }

    @GetMapping("/api/admin/feeds")
    public Map<String, Object> feeds() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("navtex", navtex.status());
        out.put("ais", ais.status());
        out.put("inbox", inbox.status());
        out.put("ocr", Map.of("available", ocr.available(), "languageData", ocr.folder()));
        Map<String, Object> weatherInfo = weather.catalog();
        out.put("weather", Map.of("folder", weatherInfo.get("folder"), "files", weatherInfo.get("files"),
                "layers", ((java.util.List<?>) weatherInfo.get("layers")).size()));
        out.put("terrain", terrain.info());
        return out;
    }
}
