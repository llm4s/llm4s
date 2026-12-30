package org.llm4s.quarkus.deployment;

import io.quarkus.deployment.IsLocalDevelopment;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.devui.spi.JsonRPCProvidersBuildItem;
import io.quarkus.devui.spi.page.CardPageBuildItem;
import io.quarkus.devui.spi.page.Page;
import org.llm4s.quarkus.runtime.Llm4sDevUIService;

class Llm4sDevUIProcessor {

    @BuildStep(onlyIf = IsLocalDevelopment.class)
    CardPageBuildItem providersCard() {
        CardPageBuildItem card = new CardPageBuildItem();
        card.addPage(Page.webComponentPageBuilder()
            .title("Try a prompt")
            .icon("font-awesome-solid:comment")
            .componentLink("qwc-llm4s-try-prompt.js"));
        return card;
    }

    @BuildStep
    JsonRPCProvidersBuildItem providerActions() {
        // Quarkus registers and exposes these methods only in local dev mode.
        return new JsonRPCProvidersBuildItem(Llm4sDevUIService.class);
    }
}
