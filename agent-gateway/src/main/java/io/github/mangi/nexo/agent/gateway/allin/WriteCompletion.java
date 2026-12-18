// Adapted from xunianooo/All-in, commit 144169bdcbc3a1654a8fd96632ae944e43ee24b0.
// Copyright (c) 2026 Gaeul. MIT License, see assets/licenses/all-in-MIT.txt.
package io.github.mangi.nexo.agent.gateway.allin;
interface WriteCompletion {
    default void onWriteStart() {}
    void onWriteComplete(boolean success);
}
