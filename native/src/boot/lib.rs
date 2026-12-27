#![feature(format_args_nl)]
#![feature(iter_intersperse)]

pub use base;
use compress::{compress_bytes, decompress_bytes};
use dtb::find_dtb_offset_for_cxx;
use format::{check_fmt, fmt_compressed, fmt_compressed_any, fmt2name};
use futility::{chromeos_blob_trailer, chromeos_vblock_size, sign_chromeos_for_cxx};
use sign::{SHA, get_sha, sha256_hash, sign_payload_for_cxx};
use std::env;

mod cli;
pub use cli::main;
mod compress;
mod cpio;
mod dtb;
mod format;
mod futility;
mod patch;
mod payload;
// Suppress warnings in generated code
#[allow(warnings)]
mod proto {
    include!(concat!(env!("OUT_DIR"), "/mod.rs"));
}
mod sign;
mod zimage;

#[cxx::bridge]
pub mod ffi {
    enum FileFormat {
        UNKNOWN,
        /* Boot formats */
        CHROMEOS,
        AOSP,
        AOSP_VENDOR,
        DHTB,
        BLOB,
        /* Compression formats */
        GZIP,
        XZ,
        LZMA,
        BZIP2,
        LZ4,
        LZ4_LEGACY,
        LZ4_LG,
        ZSTD,
        /* Unsupported compression */
        LZOP,
        /* Misc */
        MTK,
        DTB,
        ZIMAGE,
    }

    struct ZImage<'a> {
        head: &'a [u8],
        piggy: &'a [u8],
        tail: &'a [u8],
        fmt: FileFormat,
        off_inflated_size: u32,
        off_lc0: u32,
        off_lc1: u32,
        off_table: u32,
    }

    unsafe extern "C++" {
        include!("magiskboot.hpp");

        #[cxx_name = "Utf8CStr"]
        type Utf8CStrRef<'a> = base::Utf8CStrRef<'a>;

        fn cleanup();
        fn unpack(image: Utf8CStrRef, skip_decomp: bool, hdr: bool) -> i32;
        fn repack(src_img: Utf8CStrRef, out_img: Utf8CStrRef, skip_comp: bool);
        fn split_image_dtb(filename: Utf8CStrRef, skip_decomp: bool) -> i32;
    }

    extern "Rust" {
        type SHA;
        fn get_sha(use_sha1: bool) -> Box<SHA>;
        fn update(self: &mut SHA, data: &[u8]);
        fn finalize_into(self: &mut SHA, out: &mut [u8]);
        fn output_size(self: &SHA) -> usize;
        fn sha256_hash(data: &[u8], out: &mut [u8]);

        fn check_fmt(buf: &[u8]) -> FileFormat;
        fn compress_bytes(format: FileFormat, in_bytes: &[u8], out_fd: i32);
        fn decompress_bytes(format: FileFormat, in_bytes: &[u8], out_fd: i32) -> bool;
        fn fmt2name(fmt: FileFormat) -> *const c_char;
        fn fmt_compressed(fmt: FileFormat) -> bool;
        fn fmt_compressed_any(fmt: FileFormat) -> bool;

        #[cxx_name = "sign_payload"]
        fn sign_payload_for_cxx(payload: &[u8]) -> Vec<u8>;

        fn chromeos_vblock_size() -> usize;
        fn chromeos_blob_trailer() -> Vec<u8>;
        #[cxx_name = "sign_chromeos"]
        fn sign_chromeos_for_cxx(kernel: &[u8]) -> Vec<u8>;

        #[cxx_name = "find_dtb_offset"]
        fn find_dtb_offset_for_cxx(buf: &[u8]) -> i32;

        #[Self = ZImage]
        unsafe fn parse<'a>(zimg: &'a [u8]) -> UniquePtr<ZImage<'a>>;
        fn new_head(self: &ZImage, payload_sz: usize) -> Vec<u8>;
        fn new_tail(self: &ZImage, payload_sz: usize) -> Vec<u8>;
    }

    // BootImage FFI
    unsafe extern "C++" {
        include!("bootimg.hpp");
        #[cxx_name = "boot_img"]
        type BootImage;

        #[cxx_name = "get_payload"]
        fn payload(self: &BootImage) -> &[u8];
        #[cxx_name = "get_tail"]
        fn tail(self: &BootImage) -> &[u8];
        fn is_signed(self: &BootImage) -> bool;
        fn tail_off(self: &BootImage) -> u64;

        #[Self = BootImage]
        #[cxx_name = "create"]
        fn new(img: Utf8CStrRef) -> UniquePtr<BootImage>;
    }
    extern "Rust" {
        #[cxx_name = "verify"]
        fn verify_for_cxx(self: &BootImage) -> bool;
    }
}

#[inline(always)]
pub(crate) fn check_env(env: &str) -> bool {
    env::var(env).is_ok_and(|var| var == "true")
}
