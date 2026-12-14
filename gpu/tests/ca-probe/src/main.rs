// SPDX-License-Identifier: GPL-3.0-or-later

// ca-probe LIBRARY.metallib PROFILE.json [SUBSTRING...]
//
// Compiles each kernel of a metallib (those whose names hold one of the substrings, every one
// where none is given) for the device a Khronos profile describes, under the runtime's policy
// (Device::from_queries), and prints one block per kernel: whether it observes its threadgroup
// partition and is image-only (how the runtime shapes its workgroups), Metal's answers, the
// runtime facts it depends on (an imageblock, threadgroup memory, a private arena, emulated
// SIMD groups), the translator's strategies by the words they emitted, and the SPIR-V's counts of
// the instructions that cost on a GPU (barriers, atomics, loops, image and memory accesses).
// Names, counts and facts only: no code of the library is printed.
use std::collections::BTreeMap;

use metal2vulkan::device::{Device, DeviceDescription};
use metal2vulkan::library::{FunctionStage, Library};
use metal2vulkan::pipeline::{
    ComputePipelineDescriptor, FunctionDescriptor, LoweringInputs, StageSource,
};
use metal2vulkan::Budget;

/// SPIR-V opcodes worth counting, by name.
const OPS: &[(u16, &str)] = &[
    (57, "FunctionCall"),
    (59, "Variable"),
    (61, "Load"),
    (62, "Store"),
    (63, "CopyMemory"),
    (65, "AccessChain"),
    (87, "ImageSampleImplicitLod"),
    (88, "ImageSampleExplicitLod"),
    (95, "ImageFetch"),
    (96, "ImageGather"),
    (98, "ImageRead"),
    (99, "ImageWrite"),
    (112, "ConvertUToPtr"),
    (124, "Bitcast"),
    (224, "ControlBarrier"),
    (225, "MemoryBarrier"),
    (227, "AtomicLoad"),
    (228, "AtomicStore"),
    (229, "AtomicExchange"),
    (230, "AtomicCompareExchange"),
    (232, "AtomicIIncrement"),
    (234, "AtomicIAdd"),
    (240, "AtomicAnd"),
    (241, "AtomicOr"),
    (242, "AtomicXor"),
    (245, "Phi"),
    (246, "LoopMerge"),
    (247, "SelectionMerge"),
    (250, "BranchConditional"),
    (251, "Switch"),
    (252, "Kill"),
    (333, "GroupNonUniformElect"),
    (337, "GroupNonUniformBroadcast"),
    (345, "GroupNonUniformShuffle"),
];

/// Counts of each opcode in the module, and the bytes of its Workgroup variables' pointee types
/// where they are plain arrays of 32-bit scalars or vectors (the arena), and the instruction count.
fn census(words: &[u32]) -> (BTreeMap<u16, u32>, u32) {
    let mut counts = BTreeMap::new();
    let mut total = 0;
    let mut i = 5;
    while i < words.len() {
        let w = words[i];
        let (len, op) = ((w >> 16) as usize, (w & 0xffff) as u16);
        if len == 0 {
            break;
        }
        *counts.entry(op).or_insert(0) += 1;
        total += 1;
        i += len;
    }
    (counts, total)
}

/// The Workgroup variables (storage class 4) and the ids of their pointer types, and the lengths
/// of the arrays those point to where the length is a constant: the threadgroup memory's shape.
fn workgroup(words: &[u32]) -> Vec<String> {
    let mut constants = BTreeMap::new();
    let mut arrays = BTreeMap::new();
    let mut pointers = BTreeMap::new();
    let mut ints = BTreeMap::new();
    let mut floats = BTreeMap::new();
    let mut vectors = BTreeMap::new();
    let mut out = Vec::new();
    let mut i = 5;
    while i < words.len() {
        let w = words[i];
        let (len, op) = ((w >> 16) as usize, w & 0xffff);
        if len == 0 || i + len > words.len() {
            break;
        }
        let a = &words[i + 1..i + len];
        match op {
            21 if a.len() >= 2 => {
                ints.insert(a[0], a[1]);
            }
            22 if a.len() >= 2 => {
                floats.insert(a[0], a[1]);
            }
            23 if a.len() >= 3 => {
                vectors.insert(a[0], (a[1], a[2]));
            }
            43 | 50 if a.len() >= 3 => {
                constants.insert(a[1], a[2]);
            }
            28 if a.len() >= 3 => {
                arrays.insert(a[0], (a[1], a[2]));
            }
            32 if a.len() >= 3 => {
                pointers.insert(a[0], (a[1], a[2]));
            }
            59 if a.len() >= 3 && a[2] == 4 => {
                let name = match pointers.get(&a[0]) {
                    Some(&(_, pointee)) => match arrays.get(&pointee) {
                        Some(&(element, length)) => {
                            let element = match (ints.get(&element), floats.get(&element), vectors.get(&element)) {
                                (Some(bits), _, _) => format!("int{bits}"),
                                (_, Some(bits), _) => format!("float{bits}"),
                                (_, _, Some(&(c, n))) => format!("vec{n}<{}>", if ints.contains_key(&c) { "int" } else { "float" }),
                                _ => "struct".into(),
                            };
                            match constants.get(&length) {
                                Some(n) => format!("{element}[{n}]"),
                                None => format!("{element}[spec]"),
                            }
                        }
                        None => "non-array".into(),
                    },
                    None => "?".into(),
                };
                out.push(name);
            }
            _ => {}
        }
        i += len;
    }
    out
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 3 {
        eprintln!("usage: ca-probe LIBRARY.metallib PROFILE.json [SUBSTRING...]");
        std::process::exit(2);
    }
    let bytes = std::fs::read(&args[1]).expect("the library");
    let json = std::fs::read_to_string(&args[2]).expect("the profile");
    let filters = &args[3..];
    let device = Device::from_queries(DeviceDescription::from_khronos_json(&json, None).expect("a profile"))
        .expect("a device");
    let library = Library::from_metallib(&bytes).expect("a metallib");
    let names: Vec<String> = library
        .functions()
        .filter(|f| matches!(f.stage, FunctionStage::Kernel))
        .map(|f| f.name.to_string())
        .collect();
    println!("ca-probe: {} kernels", names.len());
    for name in &names {
        if !filters.is_empty() && !filters.iter().any(|f| name.contains(f.as_str())) {
            continue;
        }
        println!("== {name}");
        let function = match library.function(name) {
            Ok(f) => f,
            Err(e) => {
                println!("  function: {e}");
                continue;
            }
        };
        let budget = Budget::standard();
        let descriptor = FunctionDescriptor::new(function);
        match device.compile_function(&descriptor, &LoweringInputs::new(), &budget) {
            Ok(c) => println!(
                "  observes partition {}, image-only {}",
                c.observes_threadgroup_partition(),
                c.is_image_only()
            ),
            Err(e) => println!("  compile_function: {e}"),
        }
        let pipeline = match device.compile_compute_pipeline(
            &ComputePipelineDescriptor::new(StageSource::Function(descriptor)),
            &budget,
        ) {
            Ok(p) => p,
            Err(e) => {
                println!("  refused: {e}");
                continue;
            }
        };
        let info = &pipeline.metal_info;
        println!(
            "  max threads {} (Metal's {}), execution width {}, subgroup {:?}, flags {:?}",
            info.max_total_threads_per_threadgroup,
            info.metal_max_total_threads_per_threadgroup,
            info.thread_execution_width,
            pipeline.stage.required_subgroup_size,
            pipeline.stage.stage_flags
        );
        for d in &pipeline.dependencies {
            println!("  fact {:?} by {:?}", d.fact, d.mechanism);
        }
        println!("  workgroup variables: {:?}", workgroup(&pipeline.stage.spirv));
        let (counts, total) = census(&pipeline.stage.spirv);
        let ops: Vec<String> = OPS
            .iter()
            .filter_map(|&(op, n)| counts.get(&op).map(|c| format!("{n} {c}")))
            .collect();
        println!("  {} words, {} instructions: {}", pipeline.stage.spirv.len(), total, ops.join(", "));
        let mut strategies: Vec<_> = pipeline.stage.strategies.entries.iter().collect();
        strategies.sort_by(|a, b| b.1.words.cmp(&a.1.words));
        let top: Vec<String> = strategies
            .iter()
            .take(40)
            .map(|(k, v)| format!("{k} {}x/{}w", v.uses, v.words))
            .collect();
        println!("  strategies: {}", top.join(", "));
    }
    println!("done");
}
