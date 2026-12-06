"""Versioned request options. None deliberately means the pre-options path."""
from __future__ import annotations

import math

SCHEMA = "bbs-kimodo-generation-options/1"
DEFAULTS = dict(schema=SCHEMA, num_samples=1, cfg=True, text_weight=2.0,
                constraint_weight=2.0, transition_frames=5, postprocess=True, root_margin=0.04)


def validate_options(value):
    if value is None:
        return None
    if not isinstance(value, dict) or value.get("schema") != SCHEMA:
        raise ValueError(f"generation_options.schema must be {SCHEMA}")
    unknown = value.keys() - DEFAULTS.keys()
    if unknown:
        raise ValueError("Unknown generation_options fields: " + ", ".join(sorted(unknown)))
    result = dict(DEFAULTS, **value)
    for name in ("num_samples", "transition_frames"):
        if type(result[name]) is not int or not 1 <= result[name] <= 10:
            raise ValueError(f"generation_options.{name} must be an integer in 1..10")
    for name in ("cfg", "postprocess"):
        if type(result[name]) is not bool:
            raise ValueError(f"generation_options.{name} must be boolean")
    for name in ("text_weight", "constraint_weight", "root_margin"):
        number = result[name]
        if type(number) not in (int, float) or not math.isfinite(number) or number < 0:
            raise ValueError(f"generation_options.{name} must be a finite nonnegative number")
        if name != "root_margin" and number > 5:
            raise ValueError(f"generation_options.{name} must be 0..5")
        result[name] = float(number)
    return result


def capabilities(postprocess_available):
    return dict(schema=SCHEMA, defaults=DEFAULTS.copy(), num_samples=[1, 10],
                cfg_types=["separated", "nocfg"], weight_range=[0, 5],
                transition_frames=[1, 10], postprocess_available=bool(postprocess_available),
                seed_strategy="sequential-mod-2147483648", inference_batch_size=1,
                freeze_schema="bbs-kimodo-local-protection/1", freeze_supported=True,
                profile_schema="bbs-kimodo-target-profile/1",
                target_profile_contract=True, dynamic_profiles=False,
                dynamic_profile_mode="canonical-retarget")
