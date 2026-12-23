// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

//! Interrupt-IN servicing for the USB/IP export: one reader per endpoint.
//!
//! A platform interrupt read blocks until the device has a report, and can't be
//! aborted for a single URB. Giving every URB its own blocking read therefore
//! leaks a thread each time the host cancels (`CMD_UNLINK`) a read on a silent
//! endpoint. Steam and SDL games do that a few times a second on the Flydigi
//! Vader 5 Pro, which filled tokio's 512-thread blocking pool within minutes;
//! from then on no URB was serviced and the pad went dead until re-shared.
//!
//! Here URBs only queue, and a single reader per endpoint answers them in order.
//! A cancelled URB just leaves the queue. A report that arrives with nobody
//! waiting is kept for the next URB instead of being lost.

use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex};

use core_usbip::proto::{CmdSubmit, RetSubmit};
use tokio::sync::mpsc::UnboundedSender;

use crate::{UsbTransfer, UsbTransferResult};

#[derive(Default)]
struct Endpoint {
    waiting: VecDeque<CmdSubmit>,
    /// A reader thread is running for this endpoint.
    reading: bool,
    /// Report read after its URB was cancelled. At most one: the reader stops
    /// as soon as nobody is waiting.
    kept: Option<UsbTransferResult>,
}

type Endpoints = Arc<Mutex<HashMap<u32, Endpoint>>>;

pub(crate) struct IntInReaders {
    sink: Arc<dyn UsbTransfer>,
    tx: UnboundedSender<Vec<u8>>,
    endpoints: Endpoints,
}

impl IntInReaders {
    pub(crate) fn new(sink: Arc<dyn UsbTransfer>, tx: UnboundedSender<Vec<u8>>) -> Self {
        Self {
            sink,
            tx,
            endpoints: Endpoints::default(),
        }
    }

    /// Whether `cmd` belongs here. USB/IP doesn't carry the transfer type, but
    /// of the non-iso transfers only interrupt URBs have a polling interval.
    pub(crate) fn handles(cmd: &CmdSubmit) -> bool {
        cmd.is_in() && cmd.basic.ep != 0 && !cmd.is_iso() && cmd.interval > 0
    }

    /// Queue an URB. Must be called from within a tokio runtime.
    pub(crate) fn submit(&self, cmd: CmdSubmit) {
        let ep = cmd.basic.ep;
        let mut eps = self.endpoints.lock().unwrap();
        let state = eps.entry(ep).or_default();
        if let Some(report) = state.kept.take() {
            let _ = self.tx.send(reply(&cmd, report));
            return;
        }
        state.waiting.push_back(cmd);
        if !state.reading {
            state.reading = true;
            let (sink, tx, endpoints) =
                (self.sink.clone(), self.tx.clone(), self.endpoints.clone());
            tokio::task::spawn_blocking(move || read_loop(ep, &*sink, &tx, &endpoints));
        }
    }

    /// Drop a cancelled URB from its queue; it will get no reply.
    pub(crate) fn unlink(&self, seqnum: u32) {
        for state in self.endpoints.lock().unwrap().values_mut() {
            state.waiting.retain(|c| c.basic.seqnum != seqnum);
        }
    }
}

fn read_loop(
    ep: u32,
    sink: &dyn UsbTransfer,
    tx: &UnboundedSender<Vec<u8>>,
    endpoints: &Mutex<HashMap<u32, Endpoint>>,
) {
    loop {
        let length = {
            let mut eps = endpoints.lock().unwrap();
            let state = eps.entry(ep).or_default();
            match state.waiting.front() {
                Some(c) => c.transfer_buffer_length.max(0) as u32,
                None => {
                    state.reading = false;
                    return;
                }
            }
        };
        let report = sink.transfer(ep as u8, true, vec![0; 8], Vec::new(), length);
        let mut eps = endpoints.lock().unwrap();
        let state = eps.entry(ep).or_default();
        match state.waiting.pop_front() {
            // Sent under the lock, so a racing unlink can't be acknowledged
            // ahead of this reply (vhci resets the device on a late reply).
            Some(cmd) => {
                let _ = tx.send(reply(&cmd, report));
            }
            None => {
                if report.status == 0 {
                    state.kept = Some(report);
                }
                state.reading = false;
                return;
            }
        }
    }
}

fn reply(cmd: &CmdSubmit, mut report: UsbTransferResult) -> Vec<u8> {
    // A kept report may have been read for a longer URB than this one.
    report
        .data
        .truncate(cmd.transfer_buffer_length.max(0) as usize);
    let mut ret = RetSubmit::for_request(cmd);
    ret.status = report.status;
    ret.actual_length = report.data.len() as i32;
    ret.data = report.data;
    ret.to_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_usbip::proto::{Basic, USBIP_CMD_SUBMIT, USBIP_DIR_IN};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::mpsc;
    use std::time::Duration;

    /// A device whose reads block until the test feeds a report.
    struct FakePad {
        reports: Mutex<mpsc::Receiver<Vec<u8>>>,
        reads: Arc<AtomicUsize>,
    }

    impl UsbTransfer for FakePad {
        fn transfer(&self, _: u8, _: bool, _: Vec<u8>, _: Vec<u8>, _: u32) -> UsbTransferResult {
            self.reads.fetch_add(1, Ordering::SeqCst);
            match self.reports.lock().unwrap().recv() {
                Ok(data) => UsbTransferResult {
                    status: 0,
                    actual_length: data.len() as i32,
                    data,
                },
                Err(_) => UsbTransferResult {
                    status: -19,
                    actual_length: 0,
                    data: Vec::new(),
                },
            }
        }
        fn on_end(&self, _: Option<String>) {}
    }

    fn urb(seqnum: u32) -> CmdSubmit {
        CmdSubmit {
            basic: Basic {
                command: USBIP_CMD_SUBMIT,
                seqnum,
                devid: 1,
                direction: USBIP_DIR_IN,
                ep: 2,
            },
            transfer_flags: 0,
            transfer_buffer_length: 32,
            start_frame: 0,
            number_of_packets: 0,
            interval: 4,
            setup: [0; 8],
        }
    }

    fn seqnum_and_data(b: &[u8]) -> (u32, Vec<u8>) {
        let seqnum = u32::from_be_bytes(b[4..8].try_into().unwrap());
        (seqnum, b[core_usbip::proto::HEADER_LEN..].to_vec())
    }

    #[tokio::test]
    async fn cancelled_reads_do_not_pile_up_and_no_report_is_lost() {
        let (feed, reports) = mpsc::channel();
        let reads = Arc::new(AtomicUsize::new(0));
        let pad = Arc::new(FakePad {
            reports: Mutex::new(reports),
            reads: reads.clone(),
        });
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let readers = IntInReaders::new(pad, tx);

        // More cancels than the blocking pool has threads.
        for seq in 0..2000 {
            readers.submit(urb(seq));
            readers.unlink(seq);
        }
        readers.submit(urb(5000));
        readers.submit(urb(5001));
        feed.send(vec![1]).unwrap();
        feed.send(vec![2]).unwrap();

        let mut got = Vec::new();
        for _ in 0..2 {
            let b = tokio::time::timeout(Duration::from_secs(5), rx.recv())
                .await
                .expect("input must keep flowing after many cancels")
                .unwrap();
            got.push(seqnum_and_data(&b));
        }
        assert_eq!(got, [(5000, vec![1]), (5001, vec![2])]);
        assert!(reads.load(Ordering::SeqCst) <= 3);
        assert!(rx.try_recv().is_err(), "cancelled URBs must get no reply");
        drop(feed);
    }

    #[tokio::test]
    async fn report_arriving_after_a_cancel_goes_to_the_next_urb() {
        let (feed, reports) = mpsc::channel();
        let reads = Arc::new(AtomicUsize::new(0));
        let pad = Arc::new(FakePad {
            reports: Mutex::new(reports),
            reads: reads.clone(),
        });
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let readers = IntInReaders::new(pad, tx);

        readers.submit(urb(1));
        while reads.load(Ordering::SeqCst) == 0 {
            tokio::time::sleep(Duration::from_millis(1)).await;
        }
        readers.unlink(1);
        feed.send(vec![7]).unwrap();
        while readers.endpoints.lock().unwrap()[&2].kept.is_none() {
            tokio::time::sleep(Duration::from_millis(1)).await;
        }
        readers.submit(urb(2));
        assert_eq!(seqnum_and_data(&rx.recv().await.unwrap()), (2, vec![7]));
        drop(feed);
    }
}
