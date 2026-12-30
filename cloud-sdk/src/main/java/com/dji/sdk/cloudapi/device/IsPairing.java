package com.dji.sdk.cloudapi.device;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 *
 *
 * @author Qfei
 * @date 2026/12/30 17:46
 */
public class IsPairing {

    @JsonProperty("is_pairing")
    private Integer pairing;

    @Override
    public String toString() {
        return "IsPairing{" +
                "pairing=" + pairing +
                '}';
    }

    public Integer getPairing() {
        return pairing;
    }

    public IsPairing setPairing(Integer pairing) {
        this.pairing = pairing;
        return this;
    }
}
