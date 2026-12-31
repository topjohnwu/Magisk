use anyhow::{Result, anyhow, bail};
use object::elf::{self, Dyn32, Dyn64, FileHeader32, FileHeader64};
use object::pod::{Pod, slice_from_bytes_mut};
use object::read::elf::{FileHeader, ProgramHeader};
use object::{Endianness, FileKind};
use std::{env, fs, mem};

// Implementation adapted from https://github.com/termux/termux-elf-cleaner

// Missing ELF constants
const DT_AARCH64_BTI_PLT: u32 = elf::DT_LOPROC + 1;
const DT_AARCH64_PAC_PLT: u32 = elf::DT_LOPROC + 3;
const DT_AARCH64_VARIANT_PCS: u32 = elf::DT_LOPROC + 5;

const SUPPORTED_DT_FLAGS: u32 = elf::DF_1_NOW | elf::DF_1_GLOBAL;

fn print_remove_dynamic(name: &str, path: &str) {
    println!("Removing dynamic section entry {} in '{}'", name, path);
}

trait DynMut: Pod {
    fn tag(&self, endian: Endianness) -> u64;
    fn val(&self, endian: Endianness) -> u64;
    fn set_val(&mut self, endian: Endianness, val: u64);
    fn zero() -> Self;
}

impl DynMut for Dyn32<Endianness> {
    fn tag(&self, endian: Endianness) -> u64 {
        self.d_tag.get(endian) as u64
    }

    fn val(&self, endian: Endianness) -> u64 {
        self.d_val.get(endian) as u64
    }

    fn set_val(&mut self, endian: Endianness, val: u64) {
        self.d_val.set(endian, val as u32);
    }

    fn zero() -> Self {
        Self {
            d_tag: Default::default(),
            d_val: Default::default(),
        }
    }
}

impl DynMut for Dyn64<Endianness> {
    fn tag(&self, endian: Endianness) -> u64 {
        self.d_tag.get(endian)
    }

    fn val(&self, endian: Endianness) -> u64 {
        self.d_val.get(endian)
    }

    fn set_val(&mut self, endian: Endianness, val: u64) {
        self.d_val.set(endian, val);
    }

    fn zero() -> Self {
        Self {
            d_tag: Default::default(),
            d_val: Default::default(),
        }
    }
}

fn clean_elf<Elf, D>(bytes: &mut [u8], path: &str) -> Result<bool>
where
    Elf: FileHeader<Endian = Endianness>,
    D: DynMut,
{
    let header = Elf::parse(&*bytes)?;
    let endian = header.endian()?;
    let is_aarch64 = header.e_machine(endian) == elf::EM_AARCH64;

    let Some((offset, size)) = header
        .program_headers(endian, &*bytes)?
        .iter()
        .find(|ph| ph.p_type(endian) == elf::PT_DYNAMIC)
        .map(|ph| ph.file_range(endian))
    else {
        return Ok(false);
    };

    let start = usize::try_from(offset)?;
    let len = usize::try_from(size)?;
    let end = start
        .checked_add(len)
        .filter(|&end| end <= bytes.len())
        .ok_or_else(|| anyhow!("PT_DYNAMIC out of bounds in '{path}'"))?;

    let dyn_bytes = &mut bytes[start..end];
    let count = dyn_bytes.len() / mem::size_of::<D>();
    let (entries, _) = slice_from_bytes_mut::<D>(dyn_bytes, count)
        .map_err(|_| anyhow!("Failed to view PT_DYNAMIC entries in '{path}'"))?;

    let mut modified = false;
    let mut write_idx = 0;
    let mut end_idx = entries.len();

    for read_idx in 0..entries.len() {
        let mut entry = entries[read_idx];
        let tag = entry.tag(endian);
        if tag == elf::DT_NULL as u64 {
            end_idx = read_idx;
            break;
        }
        let remove = match u32::try_from(tag) {
            Ok(elf::DT_RPATH) => {
                print_remove_dynamic("DT_RPATH", path);
                true
            }
            Ok(elf::DT_RUNPATH) => {
                print_remove_dynamic("DT_RUNPATH", path);
                true
            }
            Ok(DT_AARCH64_BTI_PLT) if is_aarch64 => {
                print_remove_dynamic("DT_AARCH64_BTI_PLT", path);
                true
            }
            Ok(DT_AARCH64_PAC_PLT) if is_aarch64 => {
                print_remove_dynamic("DT_AARCH64_PAC_PLT", path);
                true
            }
            Ok(DT_AARCH64_VARIANT_PCS) if is_aarch64 => {
                print_remove_dynamic("DT_AARCH64_VARIANT_PCS", path);
                true
            }
            _ => false,
        };
        if remove {
            modified = true;
            continue;
        }
        if tag == elf::DT_FLAGS_1 as u64 {
            let val = entry.val(endian);
            let new_flags = val & SUPPORTED_DT_FLAGS as u64;
            if new_flags != val {
                println!(
                    "Replacing unsupported DT_FLAGS_1 {:#x} with {:#x} in '{}'",
                    val, new_flags, path
                );
                entry.set_val(endian, new_flags);
                modified = true;
            }
        }
        entries[write_idx] = entry;
        write_idx += 1;
    }

    for entry in &mut entries[write_idx..end_idx] {
        *entry = D::zero();
    }

    Ok(modified)
}

fn process_elf(path: &str) -> Result<()> {
    let mut bytes = fs::read(path)?;
    let modified = match FileKind::parse(bytes.as_slice())? {
        FileKind::Elf32 => clean_elf::<FileHeader32<Endianness>, Dyn32<Endianness>>(&mut bytes, path)?,
        FileKind::Elf64 => clean_elf::<FileHeader64<Endianness>, Dyn64<Endianness>>(&mut bytes, path)?,
        _ => bail!("Not an ELF file: '{path}'"),
    };
    if modified {
        fs::write(path, &bytes)?;
    }
    Ok(())
}

fn main() -> Result<()> {
    env::args().skip(1).try_for_each(|s| process_elf(&s))
}
