import { z } from "zod";

export const deviceId = z.string().regex(/^[a-z0-9][a-z0-9-]{0,47}$/);
export const taskId = z.string().uuid();
const app = z.string().max(200).regex(/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/);
const label = z.string().min(1).max(200);
const point = z.object({x: z.number().int().nonnegative().max(16_384), y: z.number().int().nonnegative().max(16_384)}).strict();
const selector = z.object({
  id: label.optional(),
  text: label.optional(),
  description: label.optional(),
}).strict().refine(value => Object.keys(value).length > 0, "Specify an exact selector");
const empty = z.object({}).strict();

export const commands = {
  launch: z.object({package: app}).strict(),
  tree: empty,
  find: z.object({selector}).strict(),
  wait: z.object({selector, timeoutMs: z.number().int().min(250).max(15_000).default(5000)}).strict(),
  tap: z.object({
    selector: selector.optional(),
    point: point.optional(),
    expect: selector.optional(),
  }).strict().refine(value => Boolean(value.selector) !== Boolean(value.point), "Specify one selector or point"),
  type: z.object({text: z.string().max(2000)}).strict(),
  swipe: z.object({from: point, to: point, durationMs: z.number().int().min(100).max(1500)}).strict(),
  back: empty,
  home: empty,
  screenshot: empty,
  update: z.object({
    url: z.string().url().max(1500).refine(value => {
      const url = new URL(value);
      return url.protocol === "https:" && !url.username && !url.password && !url.hash;
    }, "Specify an HTTPS APK URL"),
    sha256: z.string().regex(/^[a-f0-9]{64}$/),
    versionCode: z.number().int().min(2).max(2_100_000_000),
  }).strict(),
};

export const jobInput = z.object({
  id: taskId,
  action: z.enum(Object.keys(commands)),
  args: z.record(z.unknown()),
}).strict().transform((job, ctx) => {
  const valid = commands[job.action].safeParse(job.args);
  if (!valid.success) {
    ctx.addIssue({code: z.ZodIssueCode.custom, message: "Invalid command arguments"});
    return z.NEVER;
  }
  return {...job, args: valid.data};
});
