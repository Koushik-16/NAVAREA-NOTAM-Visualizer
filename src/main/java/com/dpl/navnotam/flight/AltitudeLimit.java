package com.dpl.navnotam.flight;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A NOTAM's lower or upper limit as written (SFC, GND, FL050, 5000FT AMSL, 1500 FT AGL, 3000M, UNL) in feet.
 * Heights above ground are taken as above sea level, which errs on the side of showing the NOTAM.
 */
record AltitudeLimit(double feet, boolean aboveGround) {

    static final double UNLIMITED = 99_999;
    private static final Pattern FLIGHT_LEVEL = Pattern.compile("^FL\\s*(\\d{1,3})$");
    private static final Pattern FEET = Pattern.compile("^(\\d{1,6})\\s*(FT|FEET|')?\\s*(AMSL|MSL|ALT|AGL|AGND|AGR|SFC)?$");
    private static final Pattern METRES = Pattern.compile("^(\\d{1,5})\\s*(M|MTR|METRES|METERS)\\s*(AMSL|MSL|AGL|AGND)?$");

    /** Null when the text says nothing that can be read as a height. */
    static AltitudeLimit parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.strip().toUpperCase(Locale.ROOT).replace(".", "");
        if (t.isEmpty()) {
            return null;
        }
        if (t.equals("SFC") || t.equals("GND") || t.equals("SURFACE") || t.equals("GROUND") || t.equals("MSL") || t.equals("SEA LEVEL")) {
            return new AltitudeLimit(0, true);
        }
        if (t.startsWith("UNL")) {
            return new AltitudeLimit(UNLIMITED, false);
        }
        Matcher m = FLIGHT_LEVEL.matcher(t);
        if (m.matches()) {
            return new AltitudeLimit(Integer.parseInt(m.group(1)) * 100.0, false);
        }
        m = FEET.matcher(t);
        if (m.matches() && (m.group(2) != null || m.group(3) != null)) {
            String ref = m.group(3);
            return new AltitudeLimit(Double.parseDouble(m.group(1)), ref != null && (ref.startsWith("AG") || ref.equals("SFC")));
        }
        m = METRES.matcher(t);
        if (m.matches()) {
            String ref = m.group(3);
            return new AltitudeLimit(Double.parseDouble(m.group(1)) * 3.28084, ref != null && ref.startsWith("AG"));
        }
        return null;
    }
}
