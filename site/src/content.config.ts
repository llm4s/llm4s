import { defineCollection } from 'astro:content';
import { z } from 'astro/zod';
import { docsLoader } from '@astrojs/starlight/loaders';
import { docsSchema } from '@astrojs/starlight/schema';

export const collections = {
  docs: defineCollection({
    loader: docsLoader(),
    // `landing: true`: a page landing/render.ts built from a landing-layout page, which draws its own heading (#3782).
    schema: docsSchema({ extend: z.object({ landing: z.boolean().optional() }) }),
  }),
};
