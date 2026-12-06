// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

public final class OnlineNeMoCtcModelConfig {
    private String model;

    public OnlineNeMoCtcModelConfig() {
        this("");
    }

    public OnlineNeMoCtcModelConfig(String model) {
        this.model = model != null ? model : "";
    }

    public String getModel() { return model; }
}
