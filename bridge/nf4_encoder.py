"""Encode on CUDA, release NF4 weights, then inject cached embeddings into Kimodo."""
from __future__ import annotations

import gc
import os


def bidirectional_inputs(module, args, kwargs):
    import torch
    mask = kwargs.get("attention_mask")
    if mask is None or mask.ndim != 2:
        raise ValueError("NF4 encoder requires a two-dimensional token padding mask")
    # Transformers 5 bypasses LlamaBiModel's old causal-mask override. A prepared
    # additive 4D padding mask preserves bidirectional attention on both APIs.
    size = mask.shape[-1]
    padding = mask[:, None, None, :].expand(-1, 1, size, -1)
    dtype = module.embed_tokens.weight.dtype
    kwargs["attention_mask"] = torch.zeros(padding.shape, dtype=dtype, device=mask.device).masked_fill(
        padding == 0, torch.finfo(dtype).min)
    kwargs["use_cache"] = False
    return args, kwargs


class PromptEncoder:
    def __init__(self, texts, embeddings):
        import torch
        if embeddings.shape != (len(texts), 4096) or not torch.isfinite(embeddings).all():
            raise ValueError("Invalid NF4 embedding; expected finite [batch, 4096]")
        self.values = {text: embeddings[index].detach().cpu() for index, text in enumerate(texts)}

    def __call__(self, texts):
        import torch
        rows = []
        for text in texts:
            if not text.strip():
                rows.append(torch.zeros(4096))
            elif text in self.values:
                rows.append(self.values[text])
            else:
                raise ValueError("Motion model requested a prompt not pre-encoded by NF4")
        return torch.stack(rows).unsqueeze(1), [1] * len(rows)


def preencode(prompt, directory):
    # Transformers 5's asynchronous safetensors materialization can access
    # released storage in a Windows worker (0xC0000005). Its supported serial
    # loader avoids that race without changing the local weights or inference.
    if os.name == "nt":
        os.environ.setdefault("HF_DEACTIVATE_ASYNC_LOAD", "1")
    import torch
    from kimodo.model.llm2vec.llm2vec import LLM2Vec
    from kimodo.sanitize import sanitize_texts

    if not torch.cuda.is_available():
        raise RuntimeError("Local NF4 route requires a CUDA GPU; CPU mode is unsupported")
    texts = sanitize_texts([prompt] if isinstance(prompt, str) else prompt)
    print("Loading local NF4 LLM2Vec on CUDA; motion weights are not loaded yet", flush=True)
    encoder = None
    try:
        encoder = LLM2Vec.from_pretrained(str(directory), local_files_only=True,
                                         torch_dtype=torch.float16, device_map={"": "cuda:0"},
                                         attn_implementation="sdpa")
        encoder.model.register_forward_pre_hook(bidirectional_inputs, with_kwargs=True)
        encoder.eval()
        with torch.inference_mode():
            embeddings = encoder.encode(texts, batch_size=1, show_progress_bar=False,
                                        device="cuda:0", convert_to_tensor=True).detach().cpu()
        cached = PromptEncoder(texts, embeddings)
    finally:
        del encoder
        gc.collect()
        torch.cuda.empty_cache()
    print("NF4 prompt encoded; released encoder weights before motion loading", flush=True)
    return cached
