package com.dji.sdk.cloudapi.device;

import com.dji.sdk.common.BaseModel;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 *
 *
 * @author Qfei
 * @date 2026/12/25 14:03
 */
public class UomRealNameTag extends BaseModel {

    @JsonProperty("uom_real_name_tag")
    private String uomRealNameTag;

    public String getUomRealNameTag() {
        return uomRealNameTag;
    }

    public UomRealNameTag setUomRealNameTag(String uomRealNameTag) {
        this.uomRealNameTag = uomRealNameTag;
        return this;
    }

    @Override
    public String toString() {
        return "UomRealNameTag{" +
                "uomRealNameTag='" + uomRealNameTag + '\'' +
                '}';
    }
}
