package com.dpl.navnotam.api;

import com.dpl.navnotam.search.BriefingService;
import com.dpl.navnotam.search.WarningFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Iterator;

/**
 * The briefing PDF for the warnings matching the same filters as the list, with the chart picture the page sends
 * (a PNG of what the map shows). Multipart, so the picture is not held to the 1 MB limit of JSON requests.
 */
@RestController
public class BriefingController {

    static final long MAX_CHART_PIXELS = 25_000_000L;

    private final BriefingService briefing;

    public BriefingController(BriefingService briefing) {
        this.briefing = briefing;
    }

    @PostMapping(value = "/api/briefing", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<byte[]> briefing(HttpServletRequest request,
                                           @RequestParam(required = false) MultipartFile chart,
                                           @RequestParam(required = false) String title,
                                           @RequestParam(required = false) String filterText,
                                           Authentication user) throws IOException {
        if (title != null && title.length() > 120) {
            throw new IllegalArgumentException("The title can be at most 120 characters.");
        }
        if (filterText != null && filterText.length() > 1000) {
            throw new IllegalArgumentException("The filter description is too long.");
        }
        BufferedImage image = chart == null || chart.isEmpty() ? null : picture(chart.getBytes());
        byte[] pdf = briefing.build(WarningFilter.from(request), title, filterText, image, user.getName());
        String name = "briefing-" + LocalDate.now(ZoneOffset.UTC) + ".pdf";
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .body(pdf);
    }

    /** The chart picture, decoded only after its size is known to be sensible. */
    static BufferedImage picture(byte[] bytes) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("The chart picture is not a PNG or JPEG.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_CHART_PIXELS || reader.getWidth(0) < 10 || reader.getHeight(0) < 10) {
                    throw new IllegalArgumentException("The chart picture is too large or too small.");
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }
}
