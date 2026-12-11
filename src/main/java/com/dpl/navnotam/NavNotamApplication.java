package com.dpl.navnotam;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.web.servlet.support.SpringBootServletInitializer;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.ObjectInputFilter;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class NavNotamApplication extends SpringBootServletInitializer {

    /**
     * The only Java objects this application ever reads back from bytes are the signed-in sessions that Spring
     * Session keeps in PostgreSQL: Spring Security's own types in standard collections. Every other class is
     * refused, as are deep, wide or large object graphs, so bytes planted in the session table cannot run code
     * through a deserialization "gadget" in some library.
     */
    static final String SERIAL_FILTER = String.join(";",
            "maxdepth=20", "maxrefs=10000", "maxbytes=1048576", "maxarray=100000",
            "java.lang.*", "java.util.*", "java.time.*",
            "org.springframework.security.**", "org.springframework.session.**", "com.dpl.navnotam.**",
            "!*");

    public static void main(String[] args) {
        installSerialFilter();
        SpringApplication.run(NavNotamApplication.class, args);
    }

    /**
     * JVM-wide, so only when this application owns the JVM (java -jar). In a shared Tomcat the same rule is
     * set with -Djdk.serialFilter in setenv, which the JVM applies before any web application starts.
     */
    static void installSerialFilter() {
        if (ObjectInputFilter.Config.getSerialFilter() != null) {
            return;
        }
        try {
            ObjectInputFilter.Config.setSerialFilter(ObjectInputFilter.Config.createFilter(SERIAL_FILTER));
        } catch (IllegalStateException alreadySet) {
            // A filter given on the command line stays in force.
        }
    }

    @Override
    protected SpringApplicationBuilder configure(SpringApplicationBuilder builder) {
        return builder.sources(NavNotamApplication.class);
    }
}
