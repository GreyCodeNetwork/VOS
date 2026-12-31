// Copyright 2024 The ChromiumOS Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

use std::collections::btree_map::Entry;
use std::collections::BTreeMap as Map;
use std::path::PathBuf;

use std::os::fd::IntoRawFd;
use std::os::unix::net::UnixStream;

use mesa3d_util::AsBorrowedDescriptor;
use mesa3d_util::FromRawDescriptor;
use mesa3d_util::Listener;
use mesa3d_util::MesaError;
use mesa3d_util::OwnedDescriptor;
use mesa3d_util::Tube;
use mesa3d_util::WaitContext;
use mesa3d_util::WaitTimeout;
use rutabaga_gfx::ResourceCreate3D;
use rutabaga_gfx::Transfer3D;

use crate::kumquat_gpu::KumquatGpu;
use crate::kumquat_gpu::KumquatGpuConnection;
use crate::kumquat_gpu::KumquatGpuResult;

enum KumquatConnection {
    GpuListener,
    GpuConnection(Box<KumquatGpuConnection>),
    // wayondroid: the guest gralloc's socket, its clients, and each
    // buffer's end of its lifetime socket (see gralloc_request)
    GrallocListener,
    GrallocConnection(Tube),
    GrallocLifetime(u32, OwnedDescriptor),
}

const GRALLOC_ALLOC: u32 = 1;
const GRALLOC_TRANSFER: u32 = 2;

fn word(b: &[u8], i: usize) -> u32 {
    u32::from_le_bytes([b[4 * i], b[4 * i + 1], b[4 * i + 2], b[4 * i + 3]])
}

fn owned(fd: UnixStream) -> OwnedDescriptor {
    // SAFETY: the fd was just taken out of its owner
    unsafe { OwnedDescriptor::from_raw_descriptor(fd.into_raw_fd()) }
}

pub struct Kumquat {
    connection_id: u64,
    wait_ctx: WaitContext,
    kumquat_gpu_opt: Option<KumquatGpu>,
    capset_names: String,
    renderer_features: String,
    gpu_listener_opt: Option<Listener>,
    gralloc_listener_opt: Option<Listener>,
    connections: Map<u64, KumquatConnection>,
}

impl Kumquat {
    fn ensure_gpu(&mut self) -> KumquatGpuResult<()> {
        if self.kumquat_gpu_opt.is_none() {
            self.kumquat_gpu_opt = Some(KumquatGpu::new(
                self.capset_names.clone(),
                self.renderer_features.clone(),
            )?);
        }
        Ok(())
    }

    /// One gralloc request, 12 little-endian words: an op and its args.
    /// ALLOC (target, format, bind, width, height, size) answers
    /// (status, resource id) with the CPU backing and a lifetime socket;
    /// TRANSFER (resource id, to host, x, y, w, h, stride) answers
    /// (status, 0) once the copy is done. Returns false on hang up.
    fn gralloc_request(&mut self, tube: &Tube) -> KumquatGpuResult<bool> {
        let mut buf = [0u8; 48];
        let (n, _) = tube.receive(&mut buf)?;
        if n == 0 {
            return Ok(false);
        }
        if n < 48 {
            return Err(MesaError::WithContext("short gralloc request").into());
        }
        self.ensure_gpu()?;
        let gpu = self.kumquat_gpu_opt.as_mut().unwrap();
        let mut reply = [0u8; 8];
        let mut status: i32 = 0;
        match word(&buf, 0) {
            GRALLOC_ALLOC => {
                let create = ResourceCreate3D {
                    target: word(&buf, 1),
                    format: word(&buf, 2),
                    bind: word(&buf, 3),
                    width: word(&buf, 4),
                    height: word(&buf, 5),
                    depth: 1,
                    array_size: 1,
                    last_level: 0,
                    nr_samples: 0,
                    flags: 0,
                };
                match gpu.gralloc_alloc(create, word(&buf, 6) as usize) {
                    Ok((resource_id, shm)) => {
                        let (ours, theirs) = UnixStream::pair().map_err(MesaError::IoError)?;
                        let ours = owned(ours);
                        self.connection_id += 1;
                        self.wait_ctx.add(self.connection_id, &ours)?;
                        self.connections.insert(
                            self.connection_id,
                            KumquatConnection::GrallocLifetime(resource_id, ours),
                        );
                        reply[4..].copy_from_slice(&resource_id.to_le_bytes());
                        tube.send(&reply, &[shm, owned(theirs)])?;
                        return Ok(true);
                    }
                    Err(e) => {
                        eprintln!("kumquat: gralloc alloc failed: {:?}", e);
                        status = -12;
                    }
                }
            }
            GRALLOC_TRANSFER => {
                let transfer = Transfer3D {
                    x: word(&buf, 3),
                    y: word(&buf, 4),
                    z: 0,
                    w: word(&buf, 5),
                    h: word(&buf, 6),
                    d: 1,
                    level: 0,
                    stride: word(&buf, 7),
                    layer_stride: 0,
                    offset: 0,
                };
                if let Err(e) = gpu.gralloc_transfer(word(&buf, 1), word(&buf, 2) != 0, transfer) {
                    eprintln!("kumquat: gralloc transfer failed: {:?}", e);
                    status = -5;
                }
            }
            _ => status = -22,
        }
        reply[..4].copy_from_slice(&status.to_le_bytes());
        tube.send(&reply, &[])?;
        Ok(true)
    }

    pub fn run(&mut self) -> KumquatGpuResult<()> {
        let events = self.wait_ctx.wait(WaitTimeout::NoTimeout)?;
        for event in events {
            let mut hung_up = false;
            match self.connections.entry(event.connection_id) {
                Entry::Occupied(mut o) => {
                    let connection = o.get_mut();
                    match connection {
                        KumquatConnection::GpuListener => {
                            if let Some(ref listener) = self.gpu_listener_opt {
                                let stream = listener.accept()?;
                                if self.kumquat_gpu_opt.is_none() {
                                    // tawc-fork: build the renderer only
                                    // after a client connects. This keeps
                                    // gfxstream host init out of app
                                    // startup for non-gfxstream users.
                                    self.kumquat_gpu_opt = Some(KumquatGpu::new(
                                        self.capset_names.clone(),
                                        self.renderer_features.clone(),
                                    )?);
                                }
                                self.connection_id += 1;
                                let new_gpu_conn = KumquatGpuConnection::new(stream);
                                self.wait_ctx.add(
                                    self.connection_id,
                                    new_gpu_conn.as_borrowed_descriptor(),
                                )?;
                                self.connections.insert(
                                    self.connection_id,
                                    KumquatConnection::GpuConnection(Box::new(new_gpu_conn)),
                                );
                            }
                        }
                        KumquatConnection::GrallocListener => {
                            if let Some(ref listener) = self.gralloc_listener_opt {
                                let tube = listener.accept()?;
                                self.connection_id += 1;
                                self.wait_ctx.add(self.connection_id, tube.as_borrowed_descriptor())?;
                                self.connections.insert(
                                    self.connection_id,
                                    KumquatConnection::GrallocConnection(tube),
                                );
                            }
                        }
                        KumquatConnection::GrallocConnection(_) => {
                            let (_, conn) = o.remove_entry();
                            let tube = match conn {
                                KumquatConnection::GrallocConnection(t) => t,
                                _ => unreachable!(),
                            };
                            let keep = event.readable
                                && match self.gralloc_request(&tube) {
                                    Ok(k) => k,
                                    Err(e) => {
                                        eprintln!("kumquat: gralloc client dropped: {:?}", e);
                                        false
                                    }
                                };
                            if keep {
                                self.connections.insert(
                                    event.connection_id,
                                    KumquatConnection::GrallocConnection(tube),
                                );
                            } else {
                                self.wait_ctx.delete(tube.as_borrowed_descriptor())?;
                            }
                            continue;
                        }
                        KumquatConnection::GrallocLifetime(resource_id, ref descriptor) => {
                            // Every guest copy of the other end is closed
                            let resource_id = *resource_id;
                            self.wait_ctx.delete(descriptor)?;
                            o.remove_entry();
                            if let Some(ref mut gpu) = self.kumquat_gpu_opt {
                                gpu.gralloc_free(resource_id);
                            }
                        }
                        KumquatConnection::GpuConnection(ref mut gpu_conn) => {
                            if event.readable {
                                if let Some(ref mut kumquat_gpu) = self.kumquat_gpu_opt {
                                    // tawc-fork: two changes vs upstream
                                    // (see 02-keep-server-alive-on-
                                    // client-error.patch header):
                                    //  1. absorb per-client errors into
                                    //     "drop just this connection"
                                    //     so one bad request can't
                                    //     take the whole server down.
                                    //  2. drop on peer EOF — the bool
                                    //     returned by process_command
                                    //     is true iff recv() returned
                                    //     0 bytes, and upstream's
                                    //     `!peer_eof && event.hung_up`
                                    //     never fires for the common
                                    //     "peer closed cleanly" case.
                                    //     Leaving the closed FD in
                                    //     wait_ctx makes Kumquat::run
                                    //     busy-spin (epoll level-
                                    //     triggered, EPOLLHUP sticky).
                                    match gpu_conn.process_command(kumquat_gpu) {
                                        Ok(peer_eof) => {
                                            hung_up = peer_eof || event.hung_up;
                                        }
                                        Err(e) => {
                                            eprintln!(
                                                "kumquat: dropping connection {} after error: {:?}",
                                                event.connection_id, e
                                            );
                                            hung_up = true;
                                        }
                                    }
                                }
                            } else if event.hung_up {
                                // tawc-fork: half-closed FD with no
                                // readable data — still remove from
                                // wait_ctx, otherwise EPOLLHUP keeps
                                // firing level-triggered.
                                hung_up = true;
                            }

                            if hung_up {
                                self.wait_ctx.delete(gpu_conn.as_borrowed_descriptor())?;
                                o.remove_entry();
                            }
                        }
                    }
                }
                Entry::Vacant(_) => {
                    return Err(MesaError::WithContext("no connection found").into())
                }
            }
        }

        Ok(())
    }
}

pub struct KumquatBuilder {
    capset_names_opt: Option<String>,
    gpu_socket_opt: Option<String>,
    gralloc_socket_opt: Option<String>,
    renderer_features_opt: Option<String>,
}

impl KumquatBuilder {
    pub fn new() -> KumquatBuilder {
        KumquatBuilder {
            capset_names_opt: None,
            gpu_socket_opt: None,
            gralloc_socket_opt: None,
            renderer_features_opt: None,
        }
    }

    pub fn set_capset_names(mut self, capset_names: String) -> KumquatBuilder {
        self.capset_names_opt = Some(capset_names);
        self
    }

    pub fn set_gpu_socket(mut self, gpu_socket_opt: Option<String>) -> KumquatBuilder {
        self.gpu_socket_opt = gpu_socket_opt;
        self
    }

    pub fn set_gralloc_socket(mut self, gralloc_socket_opt: Option<String>) -> KumquatBuilder {
        self.gralloc_socket_opt = gralloc_socket_opt;
        self
    }

    pub fn set_renderer_features(mut self, renderer_features: String) -> KumquatBuilder {
        self.renderer_features_opt = Some(renderer_features);
        self
    }

    pub fn build(self) -> KumquatGpuResult<Kumquat> {
        let connection_id: u64 = 0;
        let mut wait_ctx = WaitContext::new()?;
        let kumquat_gpu_opt: Option<KumquatGpu> = None;
        let capset_names = self.capset_names_opt.unwrap_or_default();
        let renderer_features = self.renderer_features_opt.unwrap_or_default();
        let mut gpu_listener_opt: Option<Listener> = None;
        let mut connections: Map<u64, KumquatConnection> = Default::default();

        if let Some(gpu_socket) = self.gpu_socket_opt {
            // Remove path if it exists
            let path = PathBuf::from(&gpu_socket);
            let _ = std::fs::remove_file(&path);

            let gpu_listener = Listener::bind(path)?;
            wait_ctx.add(connection_id, gpu_listener.as_borrowed_descriptor())?;
            connections.insert(connection_id, KumquatConnection::GpuListener);
            gpu_listener_opt = Some(gpu_listener);
        }

        let mut connection_id = connection_id;
        let mut gralloc_listener_opt: Option<Listener> = None;
        if let Some(gralloc_socket) = self.gralloc_socket_opt {
            let path = PathBuf::from(&gralloc_socket);
            let _ = std::fs::remove_file(&path);
            let listener = Listener::bind(path)?;
            connection_id += 1;
            wait_ctx.add(connection_id, listener.as_borrowed_descriptor())?;
            connections.insert(connection_id, KumquatConnection::GrallocListener);
            gralloc_listener_opt = Some(listener);
        }

        Ok(Kumquat {
            connection_id,
            wait_ctx,
            kumquat_gpu_opt,
            capset_names,
            renderer_features,
            gpu_listener_opt,
            gralloc_listener_opt,
            connections,
        })
    }
}
