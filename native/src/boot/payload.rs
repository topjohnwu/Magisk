use crate::compress::get_decoder;
use crate::format::check_fmt;
use crate::proto::update_metadata::DeltaArchiveManifest;
use crate::proto::update_metadata::Extent;
use crate::proto::update_metadata::mod_InstallOperation::Type;
use base::{LoggedError, LoggedResult, ReadSeekExt, ResultExt, WriteExt, error};
use byteorder::{BigEndian, ReadBytesExt};
use quick_protobuf::{BytesReader, MessageRead};
use std::fs::File;
use std::io::{BufReader, Cursor, Read, Seek, SeekFrom, Write};
use std::os::fd::FromRawFd;

macro_rules! bad_payload {
    ($msg:literal) => {{
        error!(concat!("Invalid payload: ", $msg));
        LoggedError::default()
    }};
    ($($args:tt)*) => {{
        error!("Invalid payload: {}", format_args!($($args)*));
        LoggedError::default()
    }};
}

const PAYLOAD_MAGIC: &str = "CrAU";


// Writes a byte stream sequentially across all destination extents.
// An operation's data is the concatenation of its dst_extents in order;
// extents are not necessarily contiguous. A start_block of u64::MAX
// denotes a sparse hole that is skipped. The remainder of the extents
// is zero-padded, per spec.
fn write_to_extents(
    out_file: &mut File,
    extents: &[Extent],
    block_size: u64,
    reader: &mut dyn Read,
) -> LoggedResult<()> {
    if extents.is_empty() {
        return Err(bad_payload!("dst extents not found"));
    }
    let mut buf = [0_u8; 8192];
    for ext in extents {
        let start_block = ext
            .start_block
            .ok_or_else(|| bad_payload!("start block not found"))?;
        let mut remaining = ext
            .num_blocks
            .ok_or_else(|| bad_payload!("num blocks not found"))?
            * block_size;
        if start_block != u64::MAX {
            out_file.seek(SeekFrom::Start(start_block * block_size))?;
        }
        while remaining > 0 {
            let to_read = (buf.len() as u64).min(remaining) as usize;
            let n = reader.read(&mut buf[..to_read])?;
            if n == 0 {
                if start_block != u64::MAX {
                    out_file.write_zeros(remaining as usize)?;
                }
                break;
            }
            if start_block != u64::MAX {
                out_file.write_all(&buf[..n])?;
            }
            remaining -= n as u64;
        }
    }
    if reader.read(&mut buf[..1])? > 0 {
        return Err(bad_payload!("data exceeds dst extents"));
    }
    Ok(())
}

pub fn extract_boot_from_payload(
    in_path: &str,
    partition_name: Option<&str>,
    out_path: Option<&str>,
) -> LoggedResult<()> {
    let mut reader = BufReader::new(if in_path == "-" {
        unsafe { File::from_raw_fd(0) }
    } else {
        File::open(in_path).log_with_msg(|w| write!(w, "Cannot open '{in_path}'"))?
    });

    let buf = &mut [0u8; 4];
    reader.read_exact(buf)?;

    if buf != PAYLOAD_MAGIC.as_bytes() {
        return Err(bad_payload!("invalid magic"));
    }

    let version = reader.read_u64::<BigEndian>()?;
    if version != 2 {
        return Err(bad_payload!("unsupported version: {}", version));
    }

    let manifest_len = reader.read_u64::<BigEndian>()? as usize;
    if manifest_len == 0 {
        return Err(bad_payload!("manifest length is zero"));
    }

    let manifest_sig_len = reader.read_u32::<BigEndian>()?;
    if manifest_sig_len == 0 {
        return Err(bad_payload!("manifest signature length is zero"));
    }

    let mut buf = vec![0; manifest_len];

    let manifest = {
        let manifest = &mut buf[..manifest_len];
        reader.read_exact(manifest)?;
        let mut br = BytesReader::from_bytes(manifest);
        DeltaArchiveManifest::from_reader(&mut br, manifest)?
    };
    if manifest.get_minor_version() != 0 {
        return Err(bad_payload!(
            "delta payloads are not supported, please use a full payload file"
        ));
    }

    let block_size = manifest.get_block_size() as u64;

    let partition = match partition_name {
        None => {
            let boot = manifest
                .partitions
                .iter()
                .find(|p| p.partition_name == "init_boot");
            let boot = match boot {
                Some(boot) => Some(boot),
                None => manifest
                    .partitions
                    .iter()
                    .find(|p| p.partition_name == "boot"),
            };
            boot.ok_or_else(|| bad_payload!("boot partition not found"))?
        }
        Some(name) => manifest
            .partitions
            .iter()
            .find(|p| p.partition_name.as_str() == name)
            .ok_or_else(|| bad_payload!("partition '{}' not found", name))?,
    };

    let out_str: String;
    let out_path = match out_path {
        None => {
            out_str = format!("{}.img", partition.partition_name);
            out_str.as_str()
        }
        Some(s) => s,
    };

    let mut out_file =
        File::create(out_path).log_with_msg(|w| write!(w, "Cannot write to '{out_path}'"))?;

    // Skip the manifest signature
    reader.skip(manifest_sig_len as usize)?;

    // Sort the install operations with data_offset so we will only ever need to seek forward
    // This makes it possible to support non-seekable input file descriptors
    let mut operations = partition.operations.clone();
    operations.sort_by_key(|e| e.data_offset.unwrap_or(0));
    let mut curr_data_offset: u64 = 0;

    for operation in operations.iter() {
        if matches!(operation.type_pb, Type::ZERO) {
            write_to_extents(
                &mut out_file,
                &operation.dst_extents,
                block_size,
                &mut std::io::empty(),
            )?;
            continue;
        }

        let data_len = operation
            .data_length
            .ok_or_else(|| bad_payload!("data length not found"))? as usize;

        let data_offset = operation
            .data_offset
            .ok_or_else(|| bad_payload!("data offset not found"))?;

        let data_type = operation.type_pb;

        buf.resize(data_len, 0u8);
        let data = &mut buf[..data_len];

        // Skip to the next offset and read data
        let skip = data_offset - curr_data_offset;
        reader.skip(skip as usize)?;
        reader.read_exact(data)?;
        curr_data_offset = data_offset + data_len as u64;

        match data_type {
            Type::REPLACE => {
                write_to_extents(
                    &mut out_file,
                    &operation.dst_extents,
                    block_size,
                    &mut Cursor::new(&*data),
                )?;
            }
            Type::REPLACE_BZ | Type::REPLACE_XZ => {
                let fmt = check_fmt(data);
                let mut decoder = get_decoder(fmt, Cursor::new(&*data))
                    .map_err(|_| bad_payload!("decompression failed"))?;
                write_to_extents(
                    &mut out_file,
                    &operation.dst_extents,
                    block_size,
                    decoder.as_mut(),
                )?;
            }
            _ => return Err(bad_payload!("unsupported operation type")),
        };
    }

    Ok(())
}
