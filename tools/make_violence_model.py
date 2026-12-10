"""
Builds app/src/main/assets/violence.onnx from OpenAI CLIP (ViT-B/32, MIT licence).

CLIP compares each screen frame with short text descriptions ("people fighting",
"a normal TV scene", ...). The descriptions are turned into fixed vectors here, so the
phone/TV only runs the image part, fully offline.

Model contract expected by the app (ViolenceDetector.java):
  input : [1, 3, 224, 224] float, ImageNet normalisation
  output: [1, 2] probabilities  -> index 0 = safe, index 1 = violence

Usage:  python tools/make_violence_model.py [--out PATH] [--random-init]
"""
import argparse
import os

import torch
from torch import nn

VIOLENT = [
    "a photo of people fighting violently",
    "a brutal fight scene from a movie",
    "a person punching another person in the face",
    "a person being beaten up",
    "a bloody violent scene",
    "a wounded person covered in blood",
    "a person being shot with a gun",
    "a person pointing a gun at someone",
    "a person stabbing someone with a knife",
    "a dead body lying in blood",
    "a war scene with soldiers shooting and killing",
    "a violent explosion killing people",
    "a person being tortured",
    "a gory horror movie scene",
]

SAFE = [
    "a normal scene from a TV series",
    "people talking in a room",
    "a news presenter in a studio",
    "a cartoon for children",
    "a football match",
    "people playing sports",
    "a nature landscape",
    "people eating food at a table",
    "a person cooking in a kitchen",
    "a music video with people singing",
    "a TV commercial",
    "a city street with cars",
    "a family sitting together",
    "a video game menu screen",
    "text and logos on a screen",
    "a dark black screen",
    "people walking and smiling",
    "a classroom or office",
]

INET_MEAN = [0.485, 0.456, 0.406]
INET_STD = [0.229, 0.224, 0.225]
CLIP_MEAN = [0.48145466, 0.4578275, 0.40821073]
CLIP_STD = [0.26862954, 0.26130258, 0.27577711]


class ViolenceHead(nn.Module):
    def __init__(self, clip, text_emb, scale, n_violent):
        super().__init__()
        self.vision = clip.vision_model
        self.proj = clip.visual_projection
        self.register_buffer("text", text_emb)
        self.scale = float(scale)
        self.n_violent = n_violent
        v = lambda a: torch.tensor(a).view(1, 3, 1, 1)
        self.register_buffer("in_mean", v(INET_MEAN))
        self.register_buffer("in_std", v(INET_STD))
        self.register_buffer("c_mean", v(CLIP_MEAN))
        self.register_buffer("c_std", v(CLIP_STD))

    def forward(self, x):
        x = x * self.in_std + self.in_mean          # back to 0..1
        x = (x - self.c_mean) / self.c_std          # CLIP normalisation
        f = self.proj(self.vision(pixel_values=x).pooler_output)
        f = f / f.norm(dim=-1, keepdim=True)
        p = (self.scale * f @ self.text.t()).softmax(dim=-1)
        v = p[:, : self.n_violent].sum(dim=-1, keepdim=True)
        return torch.cat([1 - v, v], dim=1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="app/src/main/assets/violence.onnx")
    ap.add_argument("--model", default="openai/clip-vit-base-patch32")
    ap.add_argument("--random-init", action="store_true", help="offline pipeline test only")
    a = ap.parse_args()

    from transformers import CLIPConfig, CLIPModel, CLIPTokenizer

    if a.random_init:
        clip = CLIPModel(CLIPConfig()).eval()
        text = torch.randn(len(VIOLENT) + len(SAFE), clip.config.projection_dim)
    else:
        clip = CLIPModel.from_pretrained(a.model).eval()
        tok = CLIPTokenizer.from_pretrained(a.model)
        with torch.no_grad():
            t = tok(VIOLENT + SAFE, padding=True, return_tensors="pt")
            text = clip.get_text_features(**t)
            if not torch.is_tensor(text):  # newer transformers may return an output object
                text = text.pooler_output if hasattr(text, "pooler_output") else text[0]
    text = text / text.norm(dim=-1, keepdim=True)
    scale = clip.logit_scale.exp().item()

    head = ViolenceHead(clip, text.detach(), scale, len(VIOLENT)).eval()
    os.makedirs(os.path.dirname(a.out) or ".", exist_ok=True)
    tmp = a.out + ".fp32.onnx"
    with torch.no_grad():
        torch.onnx.export(head, torch.zeros(1, 3, 224, 224), tmp,
                          input_names=["input"], output_names=["violence"],
                          opset_version=17, dynamo=False)

    # int8 weights: ~4x smaller and faster on TV boxes
    from onnxruntime.quantization import QuantType, quantize_dynamic
    quantize_dynamic(tmp, a.out, weight_type=QuantType.QInt8)
    os.remove(tmp)

    import onnxruntime as ort
    s = ort.InferenceSession(a.out)
    out = s.run(None, {"input": torch.randn(1, 3, 224, 224).numpy()})[0]
    print("violence.onnx ok:", out, f"{os.path.getsize(a.out) / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
