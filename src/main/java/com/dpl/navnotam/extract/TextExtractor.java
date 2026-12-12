package com.dpl.navnotam.extract;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pulls plain text out of an uploaded file. The format comes from the file's first bytes rather
 * than its name, so a misnamed PDF still works.
 */
@Component
public class TextExtractor {

    /** PDF_OCR: a scanned PDF read by OCR. IMAGE: a picture read by OCR. S124: IHO S-124 navigational warnings (GML). */
    public enum Format { PDF, DOCX, TEXT, PDF_OCR, IMAGE, S124 }

    /** Scanned pages are slow to read, so a scan is limited to this many pages. */
    static final int MAX_OCR_PAGES = 30;
    /** Larger pictures are refused before they are decoded. */
    static final long MAX_IMAGE_PIXELS = 40_000_000L;

    private final Ocr ocr;

    public TextExtractor(Ocr ocr) {
        this.ocr = ocr;
    }

    public record Extraction(Format format, String text) {
    }

    /** The upload is readable as a file but cannot yield text, with a reason a person can act on. */
    public static class UnsupportedFileException extends Exception {
        public UnsupportedFileException(String message) {
            super(message);
        }
    }

    /** Warning bulletins are short. These bounds keep a hostile or broken file from tying up the server. */
    static final int MAX_PDF_PAGES = 1000;
    static final int MAX_TEXT_CHARS = 5_000_000;

    static {
        // Refuse Word files that would expand to far more than they hold, the usual "zip bomb".
        org.apache.poi.openxml4j.util.ZipSecureFile.setMinInflateRatio(0.01);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(100L * 1024 * 1024);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxTextSize(MAX_TEXT_CHARS);
    }

    public Extraction extract(String filename, byte[] bytes) throws UnsupportedFileException, IOException {
        Extraction extraction;
        if (isPdf(bytes)) {
            String text = pdf(bytes);
            // No text layer: a scan. It is read by OCR when that is set up.
            extraction = (text == null || text.isBlank()) && ocr.available()
                    ? new Extraction(Format.PDF_OCR, ocrPdf(bytes))
                    : new Extraction(Format.PDF, text);
        } else if (isImage(bytes)) {
            if (!ocr.available()) {
                throw new UnsupportedFileException("Pictures are read with OCR, which is not set up on this server (no .dev\\tessdata\\eng.traineddata).");
            }
            extraction = new Extraction(Format.IMAGE, ocrImage(bytes));
        } else if (isZip(bytes)) {
            extraction = new Extraction(Format.DOCX, docx(bytes));
        } else if (isOleContainer(bytes)) {
            throw new UnsupportedFileException("Legacy .doc format is not supported. Save the file as .docx and upload it again.");
        } else if (looksBinary(bytes)) {
            throw new UnsupportedFileException("Unsupported file type" + describe(filename) + ". Upload a PDF, DOCX, text, S-124 or picture file.");
        } else {
            String text = decodeText(bytes);
            extraction = new Extraction(isS124(text) ? Format.S124 : Format.TEXT, text);
        }
        if (extraction.text() != null && extraction.text().length() > MAX_TEXT_CHARS) {
            throw new UnsupportedFileException("This file holds far more text than a warning bulletin. Split it into smaller files.");
        }
        return extraction;
    }

    private static String pdf(byte[] bytes) throws IOException, UnsupportedFileException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.getNumberOfPages() > MAX_PDF_PAGES) {
                throw new UnsupportedFileException("This PDF has more than " + MAX_PDF_PAGES + " pages. Split it into smaller files.");
            }
            return new PDFTextStripper().getText(document);
        } catch (InvalidPasswordException e) {
            throw new UnsupportedFileException("This PDF is password protected. Remove the password and upload it again.");
        }
    }

    /** The pages of a scanned PDF, rendered at 300 dpi in greyscale and read by OCR. */
    private String ocrPdf(byte[] bytes) throws IOException, UnsupportedFileException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.getNumberOfPages() > MAX_OCR_PAGES) {
                throw new UnsupportedFileException("This scanned PDF has more than " + MAX_OCR_PAGES + " pages. Split it into smaller files.");
            }
            org.apache.pdfbox.rendering.PDFRenderer renderer = new org.apache.pdfbox.rendering.PDFRenderer(document);
            StringBuilder text = new StringBuilder();
            for (int page = 0; page < document.getNumberOfPages(); page++) {
                java.awt.image.BufferedImage image = renderer.renderImageWithDPI(page, 300, org.apache.pdfbox.rendering.ImageType.GRAY);
                text.append(ocrText(image)).append("\n\n");
            }
            return text.toString();
        } catch (InvalidPasswordException e) {
            throw new UnsupportedFileException("This PDF is password protected. Remove the password and upload it again.");
        }
    }

    /** A picture, decoded by Java after its size is checked, then read by OCR. */
    private String ocrImage(byte[] bytes) throws IOException, UnsupportedFileException {
        try (javax.imageio.stream.ImageInputStream input = javax.imageio.ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            java.util.Iterator<javax.imageio.ImageReader> readers = javax.imageio.ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new UnsupportedFileException("This picture's format cannot be read. Use PNG, JPEG or TIFF.");
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_IMAGE_PIXELS) {
                    throw new UnsupportedFileException("This picture is too large to read (over 40 megapixels).");
                }
                return ocrText(reader.read(0));
            } finally {
                reader.dispose();
            }
        }
    }

    private String ocrText(java.awt.image.BufferedImage image) throws UnsupportedFileException {
        try {
            return ocr.read(image);
        } catch (net.sourceforge.tess4j.TesseractException e) {
            throw new UnsupportedFileException(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnsupportedFileException("Reading the scan was interrupted.");
        }
    }

    private static boolean isImage(byte[] b) {
        boolean png = b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
        boolean jpeg = b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
        boolean tiff = b.length > 4 && ((b[0] == 'I' && b[1] == 'I' && b[2] == 42 && b[3] == 0) || (b[0] == 'M' && b[1] == 'M' && b[2] == 0 && b[3] == 42));
        return png || jpeg || tiff;
    }

    /** XML in the IHO S-124 navigational warnings product: its namespace or its feature names appear near the top. */
    static boolean isS124(String text) {
        String head = text.length() > 8000 ? text.substring(0, 8000) : text;
        String trimmed = head.stripLeading();
        return trimmed.startsWith("<") && (head.contains("/S124") || head.contains("NAVWARNPreamble") || head.contains("NAVWARNPart"));
    }

    private static String docx(byte[] bytes) throws IOException, UnsupportedFileException {
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes));
             XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
            return extractor.getText();
        } catch (org.apache.poi.ooxml.POIXMLException | org.apache.poi.openxml4j.exceptions.NotOfficeXmlFileException e) {
            throw new UnsupportedFileException("This ZIP file is not a Word document. Upload a PDF, DOCX or text file.");
        } catch (IOException e) {
            if (String.valueOf(e.getMessage()).contains("Zip bomb")) {
                throw new UnsupportedFileException("This Word file expands to far more than it holds, so it was not read.");
            }
            throw e;
        }
    }

    private static String decodeText(byte[] bytes) {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    private static boolean isPdf(byte[] b) {
        return b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F';
    }

    private static boolean isZip(byte[] b) {
        return b.length > 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4;
    }

    private static boolean isOleContainer(byte[] b) {
        return b.length > 8 && (b[0] & 0xFF) == 0xD0 && (b[1] & 0xFF) == 0xCF && (b[2] & 0xFF) == 0x11 && (b[3] & 0xFF) == 0xE0;
    }

    private static boolean looksBinary(byte[] b) {
        if (b.length >= 2 && ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE || (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF)) {
            return false;
        }
        int limit = Math.min(b.length, 4096);
        for (int i = 0; i < limit; i++) {
            if (b[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String describe(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return " (" + filename.substring(filename.lastIndexOf('.')).toLowerCase(Locale.ROOT) + ")";
    }
}
