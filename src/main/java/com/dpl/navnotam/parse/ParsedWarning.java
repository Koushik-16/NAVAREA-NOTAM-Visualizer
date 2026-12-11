package com.dpl.navnotam.parse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** One warning extracted from a document, before it is matched against the database. */
public final class ParsedWarning {
    public String naturalKey;
    public String warningType;
    public String identifier;
    public String series;
    public String navarea;
    public String fir;
    public String locationIcao;
    public String locationName;
    public String issuingCountry;
    public List<String> countries = new ArrayList<>();
    public Classifier.Severity severity;
    public String category;
    public String subject;
    public String qCode;
    public String place;
    public String generalArea;
    public Instant issuedAt;
    public Instant validFrom;
    public Instant validTo;
    public boolean validToEstimated;
    public boolean permanent;
    public String schedule;
    public String lowerLimit;
    public String upperLimit;
    public String body;
    public String contentHash;
    public List<String> cancelKeys = new ArrayList<>();
    public List<ParsedArea> areas = new ArrayList<>();
    public String endedAtSource;
    /** NAVTEX message identifiers (B1B2B3B4) that broadcast this warning, space separated, or null. */
    public String navtexIds;
    /** The charts a NAVTEX warning names ("CHARTS IN 21 203"), or null. */
    public String charts;
    public int startOffset;
    public int endOffset;
}
