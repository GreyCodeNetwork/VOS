/*
 * libnb_vk.so: what the GPU server's renderer (gfxstream) loads in the place of the phone's libvulkan.so.
 *
 * The guest's driver uses functions that a phone's driver of Vulkan 1.1 (many MediaTek phones, older
 * Snapdragons) does not have, whether the app may use them or not. The renderer calls them unchecked, and
 * the server ended at an empty address before the guest had drawn anything. Two kinds:
 *
 * - Functions that Vulkan 1.2 and 1.3 took over from extensions, without their KHR or EXT ending: the
 *   driver has the extension's name, so a name it does not know is looked up once more with the ending.
 * - synchronization2 (Vulkan 1.3): the guest's driver submits all its work with vkQueueSubmit2. Where the
 *   phone has no such function under any name, the ones below do the same with Vulkan 1.0's.
 *
 * A driver that has them all is called directly, as before. The library is linked with libvulkan.so: what
 * the renderer looks up in it by dlsym, it finds there.
 */
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#ifndef DRIVER /* tests put another one here */
#define DRIVER "libvulkan.so"
#endif

typedef PFN_vkVoidFunction Fn;

static PFN_vkGetInstanceProcAddr instance_proc;
static PFN_vkGetDeviceProcAddr device_proc;
static pthread_once_t once = PTHREAD_ONCE_INIT;

/* The driver's own; one driver serves all devices */
static PFN_vkQueueSubmit queue_submit;
static PFN_vkCmdPipelineBarrier cmd_barrier;
static PFN_vkCmdWriteTimestamp cmd_timestamp;
static PFN_vkCmdSetEvent cmd_set_event;
static PFN_vkCmdResetEvent cmd_reset_event;
static PFN_vkCmdWaitEvents cmd_wait_events;

static void load(void)
{
	void *lib = dlopen(DRIVER, RTLD_NOW | RTLD_LOCAL);
	if (!lib) return;
	instance_proc = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
	device_proc = (PFN_vkGetDeviceProcAddr)dlsym(lib, "vkGetDeviceProcAddr");
}

/* ---- synchronization2 with Vulkan 1.0 ---------------------------------------------------------- */

/* The first 32 bits mean the same in both. `none`: what stands for "no stage", which 1.0 does not have */
static VkPipelineStageFlags stages(VkPipelineStageFlags2 s, VkPipelineStageFlags none)
{
	VkPipelineStageFlags r = (VkPipelineStageFlags)(s & 0x7fffffff);
	if (s & (VK_PIPELINE_STAGE_2_COPY_BIT | VK_PIPELINE_STAGE_2_RESOLVE_BIT | VK_PIPELINE_STAGE_2_BLIT_BIT |
		 VK_PIPELINE_STAGE_2_CLEAR_BIT))
		r |= VK_PIPELINE_STAGE_TRANSFER_BIT;
	if (s & (VK_PIPELINE_STAGE_2_INDEX_INPUT_BIT | VK_PIPELINE_STAGE_2_VERTEX_ATTRIBUTE_INPUT_BIT))
		r |= VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
	if (s & VK_PIPELINE_STAGE_2_PRE_RASTERIZATION_SHADERS_BIT) r |= VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT;
	if (!r) r = s ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : none;
	return r;
}

static VkAccessFlags accesses(VkAccessFlags2 a)
{
	VkAccessFlags r = (VkAccessFlags)(a & 0x7fffffff);
	if (a & (VK_ACCESS_2_SHADER_SAMPLED_READ_BIT | VK_ACCESS_2_SHADER_STORAGE_READ_BIT)) r |= VK_ACCESS_SHADER_READ_BIT;
	if (a & VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT) r |= VK_ACCESS_SHADER_WRITE_BIT;
	return r;
}

static VKAPI_ATTR VkResult VKAPI_CALL submit2(VkQueue queue, uint32_t count, const VkSubmitInfo2 *in, VkFence fence)
{
	size_t semaphores = 0, buffers = 0;
	for (uint32_t i = 0; i < count; i++) {
		semaphores += in[i].waitSemaphoreInfoCount + in[i].signalSemaphoreInfoCount;
		buffers += in[i].commandBufferInfoCount;
	}
	if (!count) return queue_submit(queue, 0, NULL, fence);
	/* Largest alignment first: values, handles, infos, then the 32-bit stages */
	char *mem = calloc(1, semaphores * (sizeof(uint64_t) + sizeof(VkSemaphore) + sizeof(VkPipelineStageFlags)) +
			   buffers * sizeof(VkCommandBuffer) +
			   count * (sizeof(VkSubmitInfo) + sizeof(VkTimelineSemaphoreSubmitInfo)));
	if (!mem) return VK_ERROR_OUT_OF_HOST_MEMORY;
	uint64_t *value = (uint64_t *)mem;
	VkSemaphore *sem = (VkSemaphore *)(value + semaphores);
	VkCommandBuffer *cb = (VkCommandBuffer *)(sem + semaphores);
	VkSubmitInfo *out = (VkSubmitInfo *)(cb + buffers);
	VkTimelineSemaphoreSubmitInfo *line = (VkTimelineSemaphoreSubmitInfo *)(out + count);
	VkPipelineStageFlags *stage = (VkPipelineStageFlags *)(line + count);

	for (uint32_t i = 0; i < count; i++) {
		const VkSubmitInfo2 *s = &in[i];
		uint32_t nw = s->pWaitSemaphoreInfos ? s->waitSemaphoreInfoCount : 0;
		uint32_t ns = s->pSignalSemaphoreInfos ? s->signalSemaphoreInfoCount : 0;
		uint32_t nc = s->pCommandBufferInfos ? s->commandBufferInfoCount : 0;
		uint64_t used = 0; /* a value other than 0: a timeline semaphore */
		out[i] = (VkSubmitInfo){
			.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = s->pNext,
			.waitSemaphoreCount = nw, .pWaitSemaphores = nw ? sem : NULL, .pWaitDstStageMask = nw ? stage : NULL,
			.commandBufferCount = nc, .pCommandBuffers = nc ? cb : NULL,
			.signalSemaphoreCount = ns, .pSignalSemaphores = ns ? sem + nw : NULL,
		};
		for (uint32_t k = 0; k < nw; k++) {
			sem[k] = s->pWaitSemaphoreInfos[k].semaphore;
			used |= value[k] = s->pWaitSemaphoreInfos[k].value;
			stage[k] = stages(s->pWaitSemaphoreInfos[k].stageMask, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
		}
		for (uint32_t k = 0; k < ns; k++) {
			sem[nw + k] = s->pSignalSemaphoreInfos[k].semaphore;
			used |= value[nw + k] = s->pSignalSemaphoreInfos[k].value;
		}
		for (uint32_t k = 0; k < nc; k++) cb[k] = s->pCommandBufferInfos[k].commandBuffer;
		if (used) {
			line[i] = (VkTimelineSemaphoreSubmitInfo){
				.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO, .pNext = s->pNext,
				.waitSemaphoreValueCount = nw, .pWaitSemaphoreValues = value,
				.signalSemaphoreValueCount = ns, .pSignalSemaphoreValues = value + nw,
			};
			out[i].pNext = &line[i];
		}
		sem += nw + ns;
		value += nw + ns;
		stage += nw;
		cb += nc;
	}
	VkResult r = queue_submit(queue, count, out, fence);
	free(mem);
	return r;
}

/* What several VkDependencyInfo ask for, as one vkCmdPipelineBarrier or vkCmdWaitEvents takes it */
struct barriers {
	VkPipelineStageFlags src, dst;
	uint32_t nm, nb, ni;
	VkMemoryBarrier *m;
	VkBufferMemoryBarrier *b;
	VkImageMemoryBarrier *i;
	void *mem;
};

static int collect(struct barriers *o, uint32_t count, const VkDependencyInfo *d)
{
	size_t nm = 0, nb = 0, ni = 0;
	VkPipelineStageFlags2 src = 0, dst = 0;
	for (uint32_t k = 0; k < count; k++) {
		nm += d[k].memoryBarrierCount;
		nb += d[k].bufferMemoryBarrierCount;
		ni += d[k].imageMemoryBarrierCount;
	}
	memset(o, 0, sizeof *o);
	o->mem = malloc(nm * sizeof *o->m + nb * sizeof *o->b + ni * sizeof *o->i + 1);
	if (!o->mem) return 0;
	o->b = o->mem;
	o->i = (VkImageMemoryBarrier *)(o->b + nb);
	o->m = (VkMemoryBarrier *)(o->i + ni);
	for (uint32_t k = 0; k < count; k++) {
		for (uint32_t j = 0; j < d[k].memoryBarrierCount; j++) {
			const VkMemoryBarrier2 *x = &d[k].pMemoryBarriers[j];
			src |= x->srcStageMask;
			dst |= x->dstStageMask;
			o->m[o->nm++] = (VkMemoryBarrier){ VK_STRUCTURE_TYPE_MEMORY_BARRIER, NULL,
				accesses(x->srcAccessMask), accesses(x->dstAccessMask) };
		}
		for (uint32_t j = 0; j < d[k].bufferMemoryBarrierCount; j++) {
			const VkBufferMemoryBarrier2 *x = &d[k].pBufferMemoryBarriers[j];
			src |= x->srcStageMask;
			dst |= x->dstStageMask;
			o->b[o->nb++] = (VkBufferMemoryBarrier){ VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER, x->pNext,
				accesses(x->srcAccessMask), accesses(x->dstAccessMask), x->srcQueueFamilyIndex,
				x->dstQueueFamilyIndex, x->buffer, x->offset, x->size };
		}
		for (uint32_t j = 0; j < d[k].imageMemoryBarrierCount; j++) {
			const VkImageMemoryBarrier2 *x = &d[k].pImageMemoryBarriers[j];
			src |= x->srcStageMask;
			dst |= x->dstStageMask;
			o->i[o->ni++] = (VkImageMemoryBarrier){ VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, x->pNext,
				accesses(x->srcAccessMask), accesses(x->dstAccessMask), x->oldLayout, x->newLayout,
				x->srcQueueFamilyIndex, x->dstQueueFamilyIndex, x->image, x->subresourceRange };
		}
	}
	o->src = stages(src, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT);
	o->dst = stages(dst, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
	return 1;
}

static VKAPI_ATTR void VKAPI_CALL barrier2(VkCommandBuffer c, const VkDependencyInfo *d)
{
	struct barriers b;
	if (!collect(&b, 1, d)) return;
	cmd_barrier(c, b.src, b.dst, d->dependencyFlags, b.nm, b.m, b.nb, b.b, b.ni, b.i);
	free(b.mem);
}

static VKAPI_ATTR void VKAPI_CALL timestamp2(VkCommandBuffer c, VkPipelineStageFlags2 s, VkQueryPool pool, uint32_t query)
{
	/* 1.0 takes one stage. The end of the pipeline is right for every one, if late. */
	VkPipelineStageFlags f = stages(s, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT);
	cmd_timestamp(c, (f & (f - 1)) ? VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT : (VkPipelineStageFlagBits)f, pool, query);
}

static VKAPI_ATTR void VKAPI_CALL set_event2(VkCommandBuffer c, VkEvent e, const VkDependencyInfo *d)
{
	struct barriers b;
	if (!collect(&b, 1, d)) return;
	cmd_set_event(c, e, b.src);
	free(b.mem);
}

static VKAPI_ATTR void VKAPI_CALL reset_event2(VkCommandBuffer c, VkEvent e, VkPipelineStageFlags2 s)
{
	cmd_reset_event(c, e, stages(s, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT));
}

static VKAPI_ATTR void VKAPI_CALL wait_events2(VkCommandBuffer c, uint32_t n, const VkEvent *e, const VkDependencyInfo *d)
{
	struct barriers b;
	if (!collect(&b, n, d)) return;
	cmd_wait_events(c, n, e, b.src, b.dst, b.nm, b.m, b.nb, b.b, b.ni, b.i);
	free(b.mem);
}

static const struct {
	const char *name, *needs;
	Fn *real;
	Fn here;
} OWN[] = {
	{ "vkQueueSubmit2", "vkQueueSubmit", (Fn *)&queue_submit, (Fn)submit2 },
	{ "vkCmdPipelineBarrier2", "vkCmdPipelineBarrier", (Fn *)&cmd_barrier, (Fn)barrier2 },
	{ "vkCmdWriteTimestamp2", "vkCmdWriteTimestamp", (Fn *)&cmd_timestamp, (Fn)timestamp2 },
	{ "vkCmdSetEvent2", "vkCmdSetEvent", (Fn *)&cmd_set_event, (Fn)set_event2 },
	{ "vkCmdResetEvent2", "vkCmdResetEvent", (Fn *)&cmd_reset_event, (Fn)reset_event2 },
	{ "vkCmdWaitEvents2", "vkCmdWaitEvents", (Fn *)&cmd_wait_events, (Fn)wait_events2 },
};

/* ---- lookup ------------------------------------------------------------------------------------ */

static Fn ask(VkInstance i, VkDevice d, const char *name)
{
	if (d) return device_proc ? device_proc(d, name) : NULL;
	return instance_proc ? instance_proc(i, name) : NULL;
}

static Fn find(VkInstance i, VkDevice d, const char *name)
{
	static const char *const ENDINGS[] = { "KHR", "EXT" };
	size_t n = strlen(name);
	Fn f = ask(i, d, name);
	if (f || !(i || d) || n < 3) return f;
	int plain = strcmp(name + n - 3, "KHR") && strcmp(name + n - 3, "EXT");
	for (size_t k = 0; plain && !f && k < sizeof ENDINGS / sizeof *ENDINGS; k++) {
		char other[128];
		if (snprintf(other, sizeof other, "%s%s", name, ENDINGS[k]) < (int)sizeof other) f = ask(i, d, other);
	}
	for (size_t k = 0; !f && k < sizeof OWN / sizeof *OWN; k++) {
		size_t own = strlen(OWN[k].name);
		if (strncmp(name, OWN[k].name, own) || (name[own] && strcmp(name + own, "KHR"))) continue;
		if (name[own] && ask(i, d, OWN[k].name)) break; /* asked by the old name, has the new one */
		Fn real = ask(i, d, OWN[k].needs);
		if (!real) break;
		__atomic_store_n(OWN[k].real, real, __ATOMIC_RELEASE);
		f = OWN[k].here;
		static int told;
		if (d && !__atomic_exchange_n(&told, 1, __ATOMIC_RELAXED))
			fprintf(stderr, "nb_vk: this phone's Vulkan driver has no synchronization2, using nb_vk's\n");
	}
	return f;
}

#define API __attribute__((visibility("default"))) VKAPI_ATTR

API Fn VKAPI_CALL vkGetDeviceProcAddr(VkDevice device, const char *name)
{
	pthread_once(&once, load);
	if (!name) return NULL;
	if (!strcmp(name, "vkGetDeviceProcAddr")) return (Fn)vkGetDeviceProcAddr;
	return find(NULL, device, name);
}

API Fn VKAPI_CALL vkGetInstanceProcAddr(VkInstance instance, const char *name)
{
	pthread_once(&once, load);
	if (!name) return NULL;
	if (!strcmp(name, "vkGetInstanceProcAddr")) return (Fn)vkGetInstanceProcAddr;
	if (!strcmp(name, "vkGetDeviceProcAddr")) return (Fn)vkGetDeviceProcAddr;
	return find(instance, NULL, name);
}
