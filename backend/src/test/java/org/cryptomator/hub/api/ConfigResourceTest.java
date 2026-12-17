package org.cryptomator.hub.api;

import org.cryptomator.hub.license.LicenseHolder;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

public class ConfigResourceTest {

	@ParameterizedTest
	@CsvSource({"http://localhost:8180,cryptomator,http://localhost:8180/realms/cryptomator",
			"https://example.com/kc,hub,https://example.com/kc/realms/hub",
			"https://example.com/kc/,hub,https://example.com/kc/realms/hub",
			"https://example.com,My Org,https://example.com/realms/My%20Org"
	})
	void testGetConfigDerivesOidcEndpointsFromPublicUrl(String publicUrl, String realm, String expectedRealmUri) {
		var license = Mockito.mock(LicenseHolder.class);
		var resource = new ConfigResource(publicUrl, realm, "cryptomatorhub", "cryptomator", "", "", license);

		var config = resource.getConfig();

		Assertions.assertEquals(expectedRealmUri + "/protocol/openid-connect/auth", config.authEndpoint());
		Assertions.assertEquals(expectedRealmUri + "/protocol/openid-connect/token", config.tokenEndpoint());
	}

	@ParameterizedTest
	@CsvSource({"foo,foo",
			"foo/,foo",
			"foo//,foo/",
			"'',''",
			"/,''"
	})
	void testTrimTrailingSlash(String in, String expected) {
		String out = ConfigResource.trimTrailingSlash(in);

		Assertions.assertEquals(expected, out);
	}
}