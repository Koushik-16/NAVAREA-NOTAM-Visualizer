package com.dpl.navnotam.extract;

import com.dpl.navnotam.config.LocalSettings;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Optical character recognition with Tesseract, offline: for scanned PDFs (no text layer) and pictures of warnings.
 * Needs the language data eng.traineddata in .dev/tessdata (or TESSDATA_PREFIX). Images reach Tesseract as decoded
 * pixels only, never as files, so its own image readers never see uploaded bytes. At most two run at once.
 */
@Component
public class Ocr {

    private static final Logger log = LoggerFactory.getLogger(Ocr.class);

    private final Path tessdata;
    private final Semaphore running = new Semaphore(2, true);
    private volatile Boolean working;

    public Ocr(LocalSettings settings) {
        String prefix = System.getenv("TESSDATA_PREFIX");
        this.tessdata = prefix != null && !prefix.isBlank() ? Path.of(prefix) : settings.home().resolve(".dev").resolve("tessdata");
    }

    public boolean available() {
        if (working == null) {
            working = Files.isRegularFile(tessdata.resolve("eng.traineddata"));
            if (!working) {
                log.info("OCR is off: no {}. Scanned PDFs and pictures are not read.", tessdata.resolve("eng.traineddata"));
            }
        }
        return working;
    }

    public String folder() {
        return tessdata.toString();
    }

    /** The text in a picture. */
    public String read(BufferedImage image) throws TesseractException, InterruptedException {
        if (!available()) {
            throw new TesseractException("OCR is not set up: " + tessdata.resolve("eng.traineddata") + " is missing.");
        }
        if (!running.tryAcquire(60, TimeUnit.SECONDS)) {
            throw new TesseractException("The server is busy reading other scans. Try again in a minute.");
        }
        try {
            Tesseract tesseract = new Tesseract();
            tesseract.setDatapath(tessdata.toString());
            tesseract.setLanguage("eng");
            tesseract.setVariable("user_defined_dpi", "300");
            // Fully automatic page layout, without orientation detection (which needs other data files).
            tesseract.setPageSegMode(3);
            return tesseract.doOCR(image);
        } catch (UnsatisfiedLinkError | NoClassDefFoundError e) {
            working = false;
            log.warn("OCR is off: the Tesseract library could not be loaded ({}). On Linux: apt install libtesseract5.", e.getMessage());
            throw new TesseractException("OCR is not available on this server.");
        } finally {
            running.release();
        }
    }
}
