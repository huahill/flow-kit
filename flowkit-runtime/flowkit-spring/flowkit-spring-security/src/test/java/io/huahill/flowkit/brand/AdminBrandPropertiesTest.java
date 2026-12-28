package io.huahill.flowkit.brand;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AdminBrandPropertiesTest {
    @Test
    void usesTheConfiguredProductName() {
        var properties = new AdminBrandProperties();
        properties.setName("  Inventory Operations  ");

        assertThat(properties.getName()).isEqualTo("Inventory Operations");
    }

    @Test
    void fallsBackToTheVadminProductNameWhenTheConfigurationIsBlank() {
        var properties = new AdminBrandProperties();
        properties.setName(" ");

        assertThat(properties.getName()).isEqualTo("FlowKit");
    }
}
