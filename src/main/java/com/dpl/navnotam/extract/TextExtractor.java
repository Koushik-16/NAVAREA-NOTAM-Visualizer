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

    public enum Format { PDF, DOCX, TEXT }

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
            extraction = new Extraction(Format.PDF, pdf(bytes));
        } else if (isZip(bytes)) {
            extraction = new Extraction(Format.DOCX, docx(bytes));
        } else if (isOleContainer(bytes)) {
            throw new UnsupportedFileException("Legacy .doc format is not supported. Save the file as .docx and upload it again.");
        } else if (looksBinary(bytes)) {
            throw new UnsupportedFileException("Unsupported file type" + describe(filename) + ". Upload a PDF, DOCX or text file.");
        } else {
            extraction = new Extraction(Format.TEXT, decodeText(bytes));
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
