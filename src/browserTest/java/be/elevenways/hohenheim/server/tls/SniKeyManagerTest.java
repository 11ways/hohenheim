package be.elevenways.hohenheim.server.tls;

import be.elevenways.protoblast.common.time.Now;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SniKeyManagerTest {

    @Test
    void missesShareTheBoundButNotTheLifetimeOfCertificates() {
        class Store extends CertificateStore {
            long snapshot;
            int lookups;

            @Override
            public long generation() {
                return snapshot;
            }

            @Override
            public String resolveAlias(String hostname) {
                lookups++;
                if (hostname.startsWith("missing")) return null;
                long version = snapshot;
                if (hostname.equals("swap.test")) snapshot++;
                return "cert-" + version;
            }
        }
        Duration offset = Now.offset();
        try {
            Store store = new Store();
            SniKeyManager manager = new SniKeyManager(store);
            assertThat(manager.resolve("first.test", "RSA")).isEqualTo("cert-0");
            for (int i = 0; i < 10_000; i++) manager.resolve("missing" + i + ".test", "RSA");
            manager.resolve("missing9999.test", "RSA");
            assertThat(store.lookups).as("1: the newest miss backs off").isEqualTo(10_001);
            manager.resolve("first.test", "RSA");
            manager.resolve("missing0.test", "RSA");
            assertThat(store.lookups).as("2: oldest hit and miss both displaced").isEqualTo(10_003);

            Now.setOffset(offset.plusSeconds(31));
            manager.resolve("first.test", "RSA");
            manager.resolve("missing0.test", "RSA");
            assertThat(store.lookups).as("3: only the miss expired").isEqualTo(10_004);
            Now.setOffset(offset.plusMinutes(5));
            manager.resolve("first.test", "RSA");
            assertThat(store.lookups).as("4: hits expire too").isEqualTo(10_005);

            assertThat(manager.resolve("swap.test", "RSA")).isEqualTo("cert-0");
            assertThat(manager.resolve("swap.test", "RSA")).as("5: reload inside lookup").isEqualTo("cert-1");
        } finally {
            Now.setOffset(offset);
        }
    }
}
