package com.willow.adapter.out.model;

import com.willow.domain.port.out.PromptRequest;

interface ModelProviderAdapter {

    ProviderModelResponse complete(PromptRequest request, ModelRoutingProperties.Route route);
}
