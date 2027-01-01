//! Bounded reads and integrity checks for prediction resources.
use std::{
    fs,
    io::{self, Read},
};

pub fn invalid(s: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, s)
}

pub fn read_file(file: &fs::File, limit: usize) -> io::Result<Vec<u8>> {
    let size = file.metadata()?.len();
    if size > limit as u64 {
        return Err(invalid("large resource"));
    }
    let mut data = Vec::with_capacity(size as usize);
    file.take((limit as u64).saturating_add(1))
        .read_to_end(&mut data)?;
    if data.len() > limit {
        return Err(invalid("large resource"));
    }
    Ok(data)
}

pub fn crc32(payload: &[u8]) -> u32 {
    static TABLE: std::sync::OnceLock<[u32; 256]> = std::sync::OnceLock::new();
    let table = TABLE.get_or_init(|| {
        let mut table = [0u32; 256];
        for (i, entry) in table.iter_mut().enumerate() {
            let mut x = i as u32;
            for _ in 0..8 {
                x = (x >> 1) ^ if x & 1 == 0 { 0 } else { 0xedb88320 };
            }
            *entry = x;
        }
        table
    });
    !payload
        .iter()
        .fold(!0u32, |x, &b| (x >> 8) ^ table[(x as u8 ^ b) as usize])
}
