package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.desktop.rfb;

import com.shinyhut.vernacular.client.VernacularConfig;

/** Clean fixture for A-RFB-ISOLATION: encapsulates Vernacular inside desktop.rfb. */
public class DesktopRfbClientFixture {

    public VernacularConfig config() {
        return new VernacularConfig();
    }
}
