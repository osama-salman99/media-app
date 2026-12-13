package work.osmosis.mediaapp;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Tests extending this ask the shared stand-in sign-in service about every cookie, as the app asks the
 * real one: it answers the owner's cookie (signed with {@link TestCookies#KEY}) as the owner and refuses
 * anyone else, and a forged cookie, with 401. Every subclass shares this one method, so tests whose other
 * settings match still share one Spring context.
 */
public abstract class WithSignInService {

    /** The key the stand-in checks cookies with: mint test cookies with it. */
    public static final String KEY = TestCookies.KEY;

    @DynamicPropertySource
    static void signInService(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", FakeAuthServer.SHARED::url);
    }
}
