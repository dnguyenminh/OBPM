package com.platform.bpm.core.dispatch;

/**
 * Resolves encrypted or Vault/KMS-referenced secrets (for webhooks and external connectors)
 * without keeping plain-text secrets hardcoded in workers.
 */
public interface SecretResolverPort {

    String resolve(String secretRefOrEncrypted);
}
