package io.flowcatalyst.platform.shared.encryption;

import java.util.Objects;

/// Outcome of [Encryption#decryptBound(String, byte[])]: a value opened under
/// the additional authenticated data it is bound to, a value sealed before
/// binding (readable, to be re-sealed bound), or nothing usable. An outcome,
/// not an exception: a legacy envelope and a value that no key opens are
/// routine at a read boundary (`docs/spec/encryption.md` §2a).
public sealed interface BoundDecryption permits BoundDecryption.Bound, BoundDecryption.Unbound, BoundDecryption.Failed {

    /// A v2 envelope the current or a previous key opened with the given AAD.
    record Bound(String plaintext) implements BoundDecryption {
        public Bound {
            Objects.requireNonNull(plaintext, "plaintext");
        }

        @Override
        public String toString() {
            return "Bound[***]";
        }
    }

    /// A v1 or v0 envelope (sealed without AAD) that a key opened: the
    /// plaintext is good, and the stored form should be re-sealed bound.
    record Unbound(String plaintext) implements BoundDecryption {
        public Unbound {
            Objects.requireNonNull(plaintext, "plaintext");
        }

        @Override
        public String toString() {
            return "Unbound[***]";
        }
    }

    /// Nothing opened; `reason` says why (a bound envelope read with another
    /// row's AAD is [Decryption.Reason#NO_MATCHING_KEY]).
    record Failed(Decryption.Reason reason) implements BoundDecryption {
        public Failed {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
