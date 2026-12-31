// tawc-fork: lib target for the kumquat server modules so embedders
// (the tawc compositor) can spin up `KumquatBuilder` on a thread
// instead of forking the upstream `kumquat` binary.

pub mod kumquat;
pub mod kumquat_gpu;

// Re-export rutabaga_gfx so embedders can reach gfxstream's
// AHB-cookie-export hook (see 04-ahb-cookie-export-hook.patch).
pub use rutabaga_gfx;
