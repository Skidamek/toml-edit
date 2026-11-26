package pl.skidam.tomledit;

import java.io.IOException;

import org.junit.jupiter.api.Test;

/** Fast fuzz smoke sweep executed on every {@code ./gradlew test}. */
class FuzzTest {
	@Test
	void mutationAndEditFuzzSmoke() throws IOException {
		FuzzMain.runFuzz(0xF022_110L, 5000);
	}
}
