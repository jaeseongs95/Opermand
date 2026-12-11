package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

import com.shinyhut.vernacular.client.VernacularConfig;

/** Red fixture for A-RFB-ISOLATION: accesses Vernacular RFB types outside desktop.rfb. */
public class AppUsesVernacular {

    public VernacularConfig leakConfig() {
        return new VernacularConfig();
    }
}
