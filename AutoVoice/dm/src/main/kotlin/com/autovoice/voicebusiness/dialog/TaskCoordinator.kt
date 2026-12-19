package com.autovoice.voicebusiness.dialog

/**
 * Compatibility name while policy call sites migrate. The single implementation lives in the
 * shared contract module so both the DM and domain code use the exact same state machine
 * without a dependency from :business back to :dm.
 */
typealias TaskCoordinator<T> = com.autovoice.business.TaskCoordinator<T>
