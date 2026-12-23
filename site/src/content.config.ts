import { defineCollection } from 'astro:content';
import { z } from 'astro/zod';
import { docsLoader } from '@astrojs/starlight/loaders';
import { docsSchema } from '@astrojs/starlight/schema';

export const collections = {
  docs: defineCollection({
    loader: docsLoader(),
    // `landing: true`: a page landing/render.ts built from a landing-layout page, which draws its own heading (#3782).
    // `newIn`: the converter's "New in 1.1" label, for a page whose `since` is newer than the version's release (#3779).
    schema: docsSchema({ extend: z.object({ landing: z.boolean().optional(), newIn: z.string().optional() }) }),
  }),
};
