mod bonds;
mod download;

use core::pin::pin;

use embassy_executor::Spawner;
use embassy_futures::select::{Either, Either3, select, select3};
use embassy_nrf::{
    Peri, bind_interrupts,
    mode::Async,
    pac,
    peripherals::{NVMC, RNG},
    rng,
    usb::vbus_detect,
};
use embassy_sync::{blocking_mutex::raw::CriticalSectionRawMutex, signal::Signal};
use embassy_time::{Duration, Ticker};
use nrf_mpsl::{Flash, Hfclk, MultiprotocolServiceLayer, SessionMem, raw};
use nrf_sdc::{self as sdc, SoftdeviceController};
use static_cell::StaticCell;
use trouble_host::{
    att::{AttClient, AttReq},
    prelude::*,
};

use crate::{
    status::{self, errors::Code},
    transfer::Decoder,
    usb,
};

bind_interrupts!(pub(crate) struct Irqs {
    EGU0_SWI0 => nrf_mpsl::LowPrioInterruptHandler;
    CLOCK_POWER => nrf_mpsl::ClockInterruptHandler, vbus_detect::InterruptHandler;
    RADIO => nrf_mpsl::HighPrioInterruptHandler;
    TIMER0 => nrf_mpsl::HighPrioInterruptHandler;
    RTC0 => nrf_mpsl::HighPrioInterruptHandler;
    RNG => rng::InterruptHandler<RNG>;
});

const NAME: &str = "Locus";
const CONNECTIONS: usize = 1;
const CHANNELS: usize = 2;

// One pending sample is enough: a slow BLE client must not delay the battery task.
static BATTERY: Signal<CriticalSectionRawMutex, u8> = Signal::new();

#[gatt_server]
struct Server {
    battery: BatteryService,
    status: StatusService,
}

#[gatt_service(uuid = service::BATTERY)]
struct BatteryService {
    // BAS has no percentage for "not sampled". Reject reads until a sample arrives.
    #[characteristic(uuid = characteristic::BATTERY_LEVEL, read, notify, value = u8::MAX)]
    level: u8,
}

#[gatt_service(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f001")]
struct StatusService {
    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f002", read, notify)]
    snapshot: [u8; 20],
    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f003", read, notify)]
    position: [u8; 16],
    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f004", read, notify)]
    errors: [u8; 12],

    // Stream endpoints have no cached value: acknowledge the Write Request
    // directly and notify raw fragments without storing them in the table.
    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f005", write, permissions(write = authenticated))]
    command: (),

    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f006", notify, permissions(cccd = authenticated))]
    reply: (),

    #[characteristic(uuid = "38324ed0-7f13-4d2e-8f52-2d19ba00f007", read, notify)]
    capacity: [u8; 9],
}

pub(crate) fn set_battery(level: u8) {
    BATTERY.signal(level);
}

pub(crate) async fn start(
    spawner: Spawner,
    mpsl_peripherals: nrf_mpsl::Peripherals<'static>,
    controller_peripherals: sdc::Peripherals<'static>,
    rng: Peri<'static, RNG>,
    nvmc: Peri<'static, NVMC>,
) -> Hfclk {
    let clock = raw::mpsl_clock_lfclk_cfg_t {
        source: raw::MPSL_CLOCK_LF_SRC_RC as u8,
        rc_ctiv: raw::MPSL_RECOMMENDED_RC_CTIV as u8,
        rc_temp_ctiv: raw::MPSL_RECOMMENDED_RC_TEMP_CTIV as u8,
        accuracy_ppm: raw::MPSL_DEFAULT_CLOCK_ACCURACY_PPM as u16,
        skip_wait_lfclk_started: raw::MPSL_DEFAULT_SKIP_WAIT_LFCLK_STARTED != 0,
    };
    static MPSL: StaticCell<MultiprotocolServiceLayer<'static>> = StaticCell::new();
    static SESSIONS: StaticCell<SessionMem<1>> = StaticCell::new();
    let mpsl = MPSL.init(
        MultiprotocolServiceLayer::with_timeslots(
            mpsl_peripherals,
            Irqs,
            clock,
            SESSIONS.init(SessionMem::new()),
        )
        .expect("MPSL owns its reserved peripherals and one flash timeslot session"),
    );
    spawner.spawn(mpsl_task(mpsl).expect("MPSL task is spawned once"));

    // USBD needs HFXO even between radio events. MPSL must own this request so
    // it cannot stop the crystal while USB is active.
    let usb_clock = mpsl
        .request_hfclk()
        .await
        .expect("USB is the only HFXO owner");
    Hfclk::wait().await.expect("MPSL starts HFXO for USB");
    let flash = Flash::take(mpsl, nvmc);
    spawner.spawn(run(controller_peripherals, rng, mpsl, flash).expect("BLE task is spawned once"));
    usb_clock
}

#[embassy_executor::task]
async fn mpsl_task(mpsl: &'static MultiprotocolServiceLayer<'static>) -> ! {
    mpsl.run().await
}

fn build_controller<'d, const N: usize>(
    peripherals: sdc::Peripherals<'d>,
    rng: &'d mut rng::Rng<'_, Async>,
    mpsl: &'d MultiprotocolServiceLayer<'static>,
    memory: &'d mut sdc::Mem<N>,
) -> Result<SoftdeviceController<'d>, sdc::Error> {
    sdc::Builder::new()?
        .support_adv()
        .support_peripheral()
        .support_le_privacy()
        .support_dle_peripheral()
        .peripheral_count(CONNECTIONS as u8)?
        .buffer_cfg(
            DefaultPacketPool::MTU as u16,
            DefaultPacketPool::MTU as u16,
            3,
            3,
        )?
        .build(peripherals, rng, mpsl, memory)
}

#[embassy_executor::task]
async fn run(
    peripherals: sdc::Peripherals<'static>,
    rng: Peri<'static, RNG>,
    mpsl: &'static MultiprotocolServiceLayer<'static>,
    flash: Flash<'static>,
) {
    let mut rng = rng::Rng::new(rng, Irqs);
    // Matches the released nRF52 BAS example's one-link, three-buffer setup.
    let mut memory = sdc::Mem::<4720>::new();
    let controller = match build_controller(peripherals, &mut rng, mpsl, &mut memory) {
        Ok(controller) => controller,
        Err(error) => {
            usb::Fault::Ble.set(
                Code::BleController,
                format_args!("BLE controller error: {error:?}"),
            );
            return;
        }
    };
    // One saved owner plus room for the phone being enrolled to replace it.
    let mut resources: HostResources<DefaultPacketPool, CONNECTIONS, CHANNELS, 1, 2> =
        HostResources::new();
    let stack = trouble_host::new(controller, &mut resources)
        .set_random_address(address())
        .set_io_capabilities(IoCapabilities::DisplayOnly)
        .build();
    let server = Server::new_default(NAME).expect("Locus fits the GAP device name");
    let mut runner = stack.runner();

    match select(
        runner.run(),
        serve(&stack, &server, bonds::Bonds::open(flash)),
    )
    .await
    {
        Either::First(Err(error)) => {
            usb::Fault::Ble.set(Code::BleHost, format_args!("BLE host error: {error:?}"))
        }
        Either::Second(Err(error)) => {
            usb::Fault::Ble.set(
                Code::BleAdvertising,
                format_args!("BLE advertising error: {error:?}"),
            );
        }
        _ => usb::Fault::Ble.set(Code::BleStopped, format_args!("BLE stopped")),
    }
    // Dropping the stack also drops SDC, so a host failure stops the radio while
    // the independent USB, GNSS and battery tasks continue.
}

fn address() -> Address {
    let low = pac::FICR.deviceaddr(0).read().to_le_bytes();
    let high = pac::FICR.deviceaddr(1).read().to_le_bytes();
    // FICR provides the device-unique address. The high two bits mark it static
    // random; unlike an example's fixed address, this is stable and per-device.
    Address::random([low[0], low[1], low[2], low[3], high[0], high[1] | 0xc0])
}

async fn serve<C: Controller>(
    stack: &Stack<'_, C, DefaultPacketPool>,
    server: &Server<'_>,
    mut bonds: bonds::Bonds,
) -> Result<(), BleHostError<C::Error>> {
    let mut peripheral = stack.peripheral();
    loop {
        bonds.restore(stack)?;
        let connection = advertise(&mut peripheral, server).await?;
        if let Err(error) = session(server, &connection, &mut bonds).await {
            usb::warn(Code::BleGatt, format_args!("BLE GATT error: {error:?}"));
        }
        if connection.raw().is_connected() {
            // A local close (failed enrollment or I/O) must finish before the
            // single controller link can advertise again. Its queued packets
            // cannot be inherited by a connection reusing the handle.
            connection.raw().disconnect();
            while !matches!(
                connection.raw().next().await,
                ConnectionEvent::Disconnected { .. }
            ) {}
        }
        // Only one link; no decoder, outstanding reply, or sender survives it.
    }
}

async fn advertise<'stack, 'server, C: Controller>(
    peripheral: &mut Peripheral<'stack, C, DefaultPacketPool>,
    server: &'server Server<'_>,
) -> Result<GattConnection<'stack, 'server, DefaultPacketPool>, BleHostError<C::Error>> {
    let mut data = [0; 31];
    let len = AdStructure::encode_slice(
        &[
            AdStructure::Flags(LE_GENERAL_DISCOVERABLE | BR_EDR_NOT_SUPPORTED),
            AdStructure::CompleteServiceUuids16(&[[0x0f, 0x18]]),
            AdStructure::CompleteLocalName(NAME.as_bytes()),
        ],
        &mut data,
    )?;
    let advertiser = peripheral
        .advertise(
            &Default::default(),
            Advertisement::ConnectableScannableUndirected {
                adv_data: &data[..len],
                scan_data: &[],
            },
        )
        .await?;

    // Keep the same accept future alive while battery samples update the table.
    // Cancelling and recreating advertising for each sample would lose connects.
    let mut accept = pin!(advertiser.accept());
    loop {
        match select(accept.as_mut(), BATTERY.wait()).await {
            Either::First(result) => {
                let connection = result?;
                connection.set_bondable(true)?;
                return Ok(connection.with_attribute_server(server)?);
            }
            Either::Second(level) => server.set(&server.battery.level, &level)?,
        }
    }
}

fn reads<T: AsGatt>(request: &AttClient<'_>, value: &Characteristic<T>) -> bool {
    match request {
        AttClient::Request(AttReq::Read { handle } | AttReq::ReadBlob { handle, .. }) => {
            *handle == value.handle
        }
        AttClient::Request(AttReq::ReadByType {
            start,
            end,
            attribute_type,
        }) => *attribute_type == value.uuid && (*start..=*end).contains(&value.handle),
        _ => false,
    }
}

async fn session(
    server: &Server<'_>,
    connection: &GattConnection<'_, '_, DefaultPacketPool>,
    bonds: &mut bonds::Bonds,
) -> Result<(), Error> {
    let mut decoder = Decoder::default();
    let mut displayed = false;
    let stream = download::Stream::new();
    let mut updates = pin!(notify(server, connection));
    let mut logs = pin!(stream.send(&server.status, connection));
    loop {
        let event = match select3(connection.next(), updates.as_mut(), logs.as_mut()).await {
            Either3::First(event) => event,
            Either3::Second(result) | Either3::Third(result) => {
                if let Err(error) = result
                    && connection.raw().is_connected()
                {
                    usb::warn(
                        Code::BleNotify,
                        format_args!("BLE notification error: {error:?}"),
                    );
                }
                return Ok(());
            }
        };
        match event {
            GattConnectionEvent::Disconnected { .. } => return Ok(()),
            GattConnectionEvent::PassKeyDisplay(key) => {
                decoder = Decoder::default();
                displayed = usb::pairing_code(key);
                if !displayed {
                    // No physical display for this attempt. Do not continue an
                    // unseen challenge or replay it when a terminal opens later.
                    return Ok(());
                }
            }
            GattConnectionEvent::PairingComplete {
                security_level: SecurityLevel::EncryptedAuthenticated,
                bond: Some(bond),
            } if displayed => {
                displayed = false;
                if let Err(error) = bonds.save(bond).await {
                    usb::warn(Code::BleGatt, format_args!("BLE bond storage: {error}"));
                    return Ok(());
                }
            }
            GattConnectionEvent::PairingComplete { .. }
            | GattConnectionEvent::PairingFailed(_)
            | GattConnectionEvent::BondLost => {
                displayed = false;
                decoder = Decoder::default();
            }
            GattConnectionEvent::Gatt {
                event: GattEvent::Write(write),
            } if write.handle() == server.status.command.handle => {
                stream
                    .write(write, &mut decoder, &server.status, connection)
                    .await?;
            }
            GattConnectionEvent::Gatt {
                event: GattEvent::Write(write),
            } if Some(write.handle()) == server.status.reply.cccd_handle => {
                let reply = if stream.busy() {
                    write.reject(AttErrorCode::PROCEDURE_ALREADY_IN_PROGRESS)?
                } else {
                    decoder = Decoder::default();
                    write.accept()?
                };
                reply.send().await;
            }
            GattConnectionEvent::Gatt { event } => {
                let request = event.payload().incoming();
                let reply = if reads(&request, &server.status.snapshot) {
                    server.set(&server.status.snapshot, &status::packet())?;
                    event.accept()?
                } else if reads(&request, &server.status.position) {
                    server.set(&server.status.position, &status::position_packet())?;
                    event.accept()?
                } else if reads(&request, &server.status.errors) {
                    server.set(&server.status.errors, &status::errors::packet())?;
                    event.accept()?
                } else if reads(&request, &server.status.capacity) {
                    server.set(&server.status.capacity, &status::capacity_packet())?;
                    event.accept()?
                } else if reads(&request, &server.battery.level)
                    && server.get(&server.battery.level)? == u8::MAX
                {
                    event.reject(AttErrorCode::UNLIKELY_ERROR)?
                } else {
                    event.accept()?
                };
                reply.send().await;
            }
            _ => {}
        }
    }
}

async fn notify(
    server: &Server<'_>,
    connection: &GattConnection<'_, '_, DefaultPacketPool>,
) -> Result<(), Error> {
    let mut tick = Ticker::every(Duration::from_secs(1));
    loop {
        // Store the latest values even when their notifications are disabled.
        match select(tick.next(), BATTERY.wait()).await {
            Either::First(()) => {
                let (snapshot, position) = status::packets();
                server
                    .status
                    .snapshot
                    .notify(connection, &snapshot, true)
                    .await?;
                server
                    .status
                    .position
                    .notify(connection, &position, true)
                    .await?;
                server
                    .status
                    .errors
                    .notify(connection, &status::errors::packet(), true)
                    .await?;
                server
                    .status
                    .capacity
                    .notify(connection, &status::capacity_packet(), true)
                    .await?;
                // Do not send a burst of missed ticks after a slow connection.
                tick.reset();
            }
            Either::Second(level) => {
                server
                    .battery
                    .level
                    .notify(connection, &level, true)
                    .await?
            }
        }
    }
}
