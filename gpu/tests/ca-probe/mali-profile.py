#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# mali-profile.py FLOOR.json OUT.json: metal2vulkan's runtime-floor profile with the limits of a
# Mali-G610 MC2 (subgroups of 16 lanes, 32 KiB of shared memory), for ca-probe. An approximation of
# the phone's driver: the floor's features, these limits.
import json, sys
SET = {
    "subgroupSize": 16, "minSubgroupSize": 16, "maxSubgroupSize": 16,
    "maxComputeSharedMemorySize": 32768, "maxComputeWorkGroupInvocations": 512,
    "maxComputeWorkGroupSize": [512, 512, 64], "maxComputeWorkgroupSubgroups": 32,
}
def walk(o):
    if isinstance(o, dict):
        for k, v in o.items():
            if k in SET:
                o[k] = SET[k]
            else:
                walk(v)
    elif isinstance(o, list):
        for v in o:
            walk(v)
d = json.load(open(sys.argv[1]))
walk(d)
props = d["capabilities"]["m2v_runtime_floor"].setdefault("properties", {})
props.setdefault("VkPhysicalDeviceVulkan11Properties", {})["subgroupSize"] = 16
v13 = props.setdefault("VkPhysicalDeviceVulkan13Properties", {})
v13.update(minSubgroupSize=16, maxSubgroupSize=16, maxComputeWorkgroupSubgroups=32)
json.dump(d, open(sys.argv[2], "w"), indent=1)
