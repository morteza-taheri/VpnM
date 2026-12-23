package vn.unlimit.routing;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.*;

public class UserInitiatedDisconnectRegistryTest {
    @After
    public void tearDown() {
        UserInitiatedDisconnectRegistry.clearForTests();
    }

    @Test
    public void markerIsConsumedOnceForExactOwner() {
        UserInitiatedDisconnectRegistry.mark("owner-A");

        assertTrue(UserInitiatedDisconnectRegistry.consume("owner-A"));
        assertFalse(UserInitiatedDisconnectRegistry.consume("owner-A"));
    }

    @Test
    public void markerCannotBeConsumedByAnotherSessionOwner() {
        UserInitiatedDisconnectRegistry.mark("owner-A");

        assertFalse(UserInitiatedDisconnectRegistry.consume("owner-B"));
        assertTrue(UserInitiatedDisconnectRegistry.consume("owner-A"));
    }

    @Test
    public void blankTokensAreIgnored() {
        UserInitiatedDisconnectRegistry.mark("  ");

        assertFalse(UserInitiatedDisconnectRegistry.consume("  "));
        assertFalse(UserInitiatedDisconnectRegistry.consume(null));
    }
}
