// SPDX-License-Identifier: AGPL-3.0-only

package com.k2fsa.sherpa.onnx;

public final class OnlineToneCtcModelConfig {
    private String model;

    public OnlineToneCtcModelConfig() {
        this("");
    }

    public OnlineToneCtcModelConfig(String model) {
        this.model = model != null ? model : "";
    }

    public String getModel() { return model; }
}
