package com.scanales.homedir.character;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Rollout flag for the verified developer character (epic #1614). Off by default; callers that sync
 * evidence or render character surfaces must check it. Unlinking and opt-out ({@link
 * EvidenceLedger#removeSource}) must work whatever its value.
 */
@ApplicationScoped
public class CharacterFeatureFlags {

  @ConfigProperty(name = "character.enabled", defaultValue = "false")
  boolean enabled;

  public boolean enabled() {
    return enabled;
  }
}
