//! Resolve an immutable, validated layout against the keys a host can show.
//! Indices refer to the host's original actions. No action comes from a file.
use super::{directory, path, Kind, Shelf};
use std::{
    collections::HashMap,
    ffi::{c_char, CStr},
    panic::catch_unwind,
    ptr, slice,
};

pub(super) struct Placement {
    pub key: String,
    pub weight: Option<u32>,
}

#[derive(Default)]
pub struct Layout(pub(super) HashMap<String, HashMap<String, Placement>>);

#[repr(C)]
pub struct KeySlot {
    pub id: *const c_char,
    pub row: u32,
    pub action: u32,
    pub weight: f64,
}

impl Layout {
    pub(super) fn resolve(&self, mode: &str, slots: &[(&str, u32)]) -> Option<Vec<(u32, f64)>> {
        let map = self.0.get(mode)?;
        let mut present = HashMap::with_capacity(map.len());
        for (index, &(id, _)) in slots.iter().enumerate() {
            if map.contains_key(id) && present.insert(id, index as u32).is_some() {
                return None;
            }
        }
        if present.len() != map.len() {
            return None;
        }
        let mut plan: Vec<_> = slots
            .iter()
            .enumerate()
            .map(|(index, &(id, _))| match map.get(id) {
                Some(item) => (
                    present[item.key.as_str()],
                    f64::from(item.weight.unwrap_or(0)),
                ),
                None => (index as u32, 0.),
            })
            .collect();

        // Normalize each adjacent run on its own row. An unlisted key or a
        // break in a split keyboard is a boundary, even in the same row.
        let mut start = 0;
        while start < slots.len() {
            if plan[start].1 == 0. {
                start += 1;
                continue;
            }
            let mut end = start;
            let mut total = 0.;
            while end < slots.len() && slots[end].1 == slots[start].1 && plan[end].1 > 0. {
                total += plan[end].1;
                end += 1;
            }
            for (_, width) in &mut plan[start..end] {
                *width *= (end - start) as f64 / total;
            }
            start = end;
        }
        Some(plan)
    }
}

/// # Safety
/// user is NULL or a borrowed UTF-8 directory. Keep one snapshot for the
/// presentation. Release the owned return value with prelude_layout_close.
#[no_mangle]
pub unsafe extern "C" fn prelude_layout_open(user: *const c_char) -> *mut Layout {
    catch_unwind(|| {
        let shelf = Shelf::read(&path(&directory(user)?, Kind::Layout), Kind::Layout).ok()?;
        let i = shelf.index(shelf.selected.as_deref()?)?;
        Some(Box::into_raw(Box::new(
            shelf.entries.into_iter().nth(i)?.layout,
        )))
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

/// # Safety
/// layout must be NULL or a live snapshot returned by prelude_layout_open.
/// It cannot be used again after this call.
#[no_mangle]
pub unsafe extern "C" fn prelude_layout_close(layout: *mut Layout) {
    if !layout.is_null() {
        drop(Box::from_raw(layout));
    }
}

/// # Safety
/// layout must be NULL or a live snapshot. mode is a borrowed C string.
#[no_mangle]
pub unsafe extern "C" fn prelude_layout_has(layout: *const Layout, mode: *const c_char) -> i32 {
    if layout.is_null() || mode.is_null() {
        return 0;
    }
    i32::from(
        CStr::from_ptr(mode)
            .to_str()
            .is_ok_and(|m| (*layout).0.contains_key(m)),
    )
}

/// # Safety
/// layout is NULL or a live snapshot. slots is a unique writable array of
/// count initialized elements. mode and each id are borrowed UTF-8 strings
/// outside that array. Failure leaves all slots untouched.
#[no_mangle]
pub unsafe extern "C" fn prelude_layout_apply(
    layout: *const Layout,
    mode: *const c_char,
    slots: *mut KeySlot,
    count: usize,
) -> i32 {
    if layout.is_null() || mode.is_null() || slots.is_null() || !(1..=256).contains(&count) {
        return 0;
    }
    catch_unwind(|| {
        let mode = CStr::from_ptr(mode).to_str().ok()?;
        let slots = slice::from_raw_parts_mut(slots, count);
        let mut input = Vec::with_capacity(count);
        for slot in slots.iter() {
            if slot.id.is_null() {
                return None;
            }
            input.push((CStr::from_ptr(slot.id).to_str().ok()?, slot.row));
        }
        let plan = (*layout).resolve(mode, &input)?;
        for (slot, (index, width)) in slots.iter_mut().zip(plan) {
            slot.action = index;
            slot.weight = width;
        }
        Some(1)
    })
    .ok()
    .flatten()
    .unwrap_or(0)
}
