package com.dji.sdk.cloudapi.device;

import com.dji.sdk.common.BaseModel;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * @author Qfei
 * @date 2024/5/10 18:37
 */
public class WirelessLinkTopoAll extends BaseModel {

    @JsonProperty("wireless_link_topo_all")
    private WirelessLinkTopo wirelessLinkTopoAll;

    public WirelessLinkTopo getWirelessLinkTopoAll() {
        return wirelessLinkTopoAll;
    }

    public WirelessLinkTopoAll setWirelessLinkTopoAll(WirelessLinkTopo wirelessLinkTopoAll) {
        this.wirelessLinkTopoAll = wirelessLinkTopoAll;
        return this;
    }

    @Override
    public String toString() {
        return "WirelessLinkTopoAll{" +
                "wirelessLinkTopoAll=" + wirelessLinkTopoAll +
                '}';
    }
}
