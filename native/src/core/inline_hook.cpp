/**
 * @file inline_hook.cpp
 * @brief Inline hook entry. arm64 tries stealth hook, then Dobby.
 */

#include "core/native_api.h"

#include <dlfcn.h>
#include <dobby.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <unistd.h>

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <unordered_map>
#include <vector>

#include <commplant.hpp>

#include "common/config.h"
#include "common/logging.h"

namespace {

constexpr uintptr_t kStealthPage = 4096;
constexpr uint32_t kMaxSites = 32;
constexpr uint32_t kStealthAbi = 4;

#ifndef PR_STEALTH_HOOK
#define PR_STEALTH_HOOK 0x5354484bu
#endif
constexpr unsigned long kCmdRegister = 1;
constexpr unsigned long kCmdUnregister = 2;
constexpr unsigned long kCmdInfo = 4;
constexpr unsigned long kCmdActivate = 6;
constexpr uint32_t kModeInline = 3;
constexpr uint32_t kFlagDeferUxn = 1u << 3;

struct stealth_hook_site {
    uint32_t offset;
    uint32_t mode;
    uint32_t flags;
    uint32_t reserved;
    uint64_t handler;
    uint64_t user_data;
    uint64_t entry_out;
    uint64_t body_out;
};

struct stealth_hook_reg {
    uint32_t pid;
    uint32_t nr_sites;
    uint32_t flags;
    uint32_t generation;
    uint64_t page_addr;
    uint64_t recomp_out;
    stealth_hook_site sites[kMaxSites];
};

struct stealth_hook_unreg {
    uint32_t pid;
    uint32_t generation;
    uint64_t page_addr;
};

struct stealth_hook_info {
    uint32_t version;
    uint32_t page_count;
    uint64_t abort_hits;
    uint64_t abort_misses;
    uint64_t far_redirects;
    uint64_t recomp_allocs;
    uint64_t hot_rebuilds;
    uint64_t write_traps;
    uint64_t vma_events;
};

// Direct tail branch preserves SP, all argument registers, and the caller LR.
// Published stubs stay RX and are retained until process exit.
struct Trampoline {
    uint32_t insn[2];
};
static_assert(sizeof(Trampoline) == 8);

struct Site {
    uintptr_t original;
    uintptr_t replace;
    Trampoline *tramp;
    bool stealth;
};

struct Page {
    bool stealth = false;
    bool dobby = false;
    std::vector<Site> sites;
};

struct State {
    std::mutex mu;
    int stealth = 0;  // 0 unknown, 1 present, -1 absent
    std::unordered_map<uintptr_t, uint32_t> generations;
    std::unordered_map<uintptr_t, Page> pages;
    std::unordered_map<uintptr_t, uintptr_t> owner;
};

State &S() {
    static State state;
    return state;
}

int StealthPrctl(unsigned long cmd, void *arg) {
    return prctl(static_cast<int>(PR_STEALTH_HOOK), cmd, reinterpret_cast<unsigned long>(arg), 0UL,
                 0UL);
}

bool StealthPresent(State &st) {
#if !defined(__aarch64__)
    (void)st;
    return false;
#else
    if (st.stealth != 0) return st.stealth > 0;
    stealth_hook_info info{};
    if (StealthPrctl(kCmdInfo, &info) != 0) {
        LOGW("stealth hook unavailable (errno {}), using Dobby", errno);
        st.stealth = -1;
        return false;
    }
    if (info.version != kStealthAbi) {
        LOGW("stealth ABI {} unsupported (expected {}), using Dobby", info.version, kStealthAbi);
        st.stealth = -1;
        return false;
    }
    st.stealth = 1;
    LOGI("stealth hook ABI {}", info.version);
    return true;
#endif
}

Trampoline *AllocTramp(uintptr_t target) {
    constexpr uintptr_t reach = (1u << 27) - kStealthPage;
    const auto anchor = target & ~(kStealthPage - 1);
    for (uintptr_t step = 1; step <= 512; ++step) {
        const auto distance = step * (reach / 512 / kStealthPage) * kStealthPage;
        for (int direction : {-1, 1}) {
            if (direction < 0 && anchor <= distance) continue;
            if (direction > 0 && anchor > UINTPTR_MAX - distance) continue;
            const auto hint = direction < 0 ? anchor - distance : anchor + distance;
            void *mem = commplant::MmapHidden(reinterpret_cast<void *>(hint), kStealthPage,
                PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
            if (mem == MAP_FAILED) continue;
            const auto pc = reinterpret_cast<uintptr_t>(mem) + 4;
            const auto delta = static_cast<int64_t>(target) - static_cast<int64_t>(pc);
            if ((delta & 3) || delta < -(1LL << 27) || delta >= (1LL << 27)) {
                munmap(mem, kStealthPage);
                continue;
            }
            auto *tramp = static_cast<Trampoline *>(mem);
            tramp->insn[0] = 0xD503245F; // BTI c
            tramp->insn[1] = 0x14000000 | (static_cast<uint32_t>(delta / 4) & 0x03ffffff);
            __builtin___clear_cache(static_cast<char *>(mem), static_cast<char *>(mem) + sizeof(*tramp));
            if (mprotect(mem, kStealthPage, PROT_READ | PROT_EXEC) == 0) return tramp;
            munmap(mem, kStealthPage);
        }
    }
    return nullptr;
}

void FreeTramp(State &, Trampoline *) {
    // Detached handlers may still call original. No timer proves quiescence.
}

void LogSite(const char *verb, void *original) {
    if constexpr (!commposed::native::kIsDebugBuild) return;
    Dl_info info{};
    if (dladdr(original, &info)) {
        LOGD("{} {} ({}) from {} ({})", verb,
             info.dli_sname ? info.dli_sname : "(unknown symbol)",
             info.dli_saddr ? info.dli_saddr : original,
             info.dli_fname ? info.dli_fname : "(unknown file)", info.dli_fbase);
    }
}

bool PublishBodies(State &, std::vector<Site> &sites, const stealth_hook_reg &reg) {
    for (uint32_t i = 0; i < reg.nr_sites; ++i) {
        if (reg.sites[i].body_out == 0) return false;
        Site *match = nullptr;
        for (auto &site : sites) {
            if ((site.original & (kStealthPage - 1)) != reg.sites[i].offset) continue;
            match = &site;
            break;
        }
        if (!match) return false;
        if (!match->tramp) {
            match->tramp = AllocTramp(static_cast<uintptr_t>(reg.sites[i].body_out));
            if (!match->tramp) return false;
        }
    }
    return true;
}

bool UnregisterPage(State &st, uintptr_t page);

bool ActivatePage(State &st, uintptr_t page) {
    auto token = st.generations.find(page);
    if (token == st.generations.end()) return false;
    stealth_hook_unreg command{0, token->second, page};
    return StealthPrctl(kCmdActivate, &command) == 0;
}

bool RegisterPage(State &st, uintptr_t page, std::vector<Site> &sites, bool activate) {
    if (sites.empty() || sites.size() > kMaxSites) return false;
    stealth_hook_reg reg{};
    reg.pid = 0;
    reg.nr_sites = static_cast<uint32_t>(sites.size());
    reg.flags = kFlagDeferUxn;
    reg.generation = st.generations.contains(page) ? st.generations.at(page) : 0;
    reg.page_addr = page;
    for (uint32_t i = 0; i < reg.nr_sites; ++i) {
        reg.sites[i].offset = static_cast<uint32_t>(sites[i].original & (kStealthPage - 1));
        reg.sites[i].mode = kModeInline;
        reg.sites[i].handler = sites[i].replace;
    }
    if (StealthPrctl(kCmdRegister, &reg) != 0) {
        LOGW("stealth REGISTER page {:#x} ({} sites) failed: {}", page, reg.nr_sites, errno);
        return false;
    }
    st.generations[page] = reg.generation;
    if (!PublishBodies(st, sites, reg)) {
        LOGW("stealth REGISTER page {:#x} could not prepare originals", page);
        UnregisterPage(st, page);
        return false;
    }
    if (!activate) return true;
    if (!ActivatePage(st, page)) {
        LOGW("stealth ACTIVATE page {:#x} failed: {}", page, errno);
        UnregisterPage(st, page);
        return false;
    }
    return true;
}

bool UnregisterPage(State &st, uintptr_t page) {
    auto token = st.generations.find(page);
    if (token == st.generations.end()) return true;
    stealth_hook_unreg unreg{};
    unreg.pid = 0;
    unreg.generation = token->second;
    unreg.page_addr = page;
    if (StealthPrctl(kCmdUnregister, &unreg) != 0 && errno != ENOENT) {
        LOGW("stealth UNREGISTER page {:#x} failed: {}", page, errno);
        return false;
    }
    st.generations.erase(page);
    return true;
}

// 0 installed, 1 caller should use Dobby, -1 page stays stealth and this site was not installed.
int TryStealth(State &st, Page &page, uintptr_t page_addr, uintptr_t original, uintptr_t replace,
               void **backup, const std::function<void(void *)> &publish) {
    if (!StealthPresent(st)) return 1;
    if (page.dobby) return 1;
    if ((original & 3) != 0 || page.sites.size() >= kMaxSites) {
        return page.stealth ? -1 : 1;
    }

    auto previous = page.sites;
    Site site{original, replace, nullptr, true};
    auto next = previous;
    next.push_back(site);

    const auto old_generation = st.generations.contains(page_addr) ? st.generations.at(page_addr) : 0;
    bool prepared = RegisterPage(st, page_addr, next, false);
    if (prepared) {
        if (backup) *backup = next.back().tramp;
        if (publish) publish(next.back().tramp);
    }
    // The replacement may call original on the first redirected invocation.
    // Publish the caller's pointer before the kernel arms UXN.
    if (!prepared || !ActivatePage(st, page_addr)) {
        if (prepared && backup) *backup = nullptr;
        const auto current = st.generations.contains(page_addr) ? st.generations.at(page_addr) : 0;
        if (current != old_generation) {
            if (!UnregisterPage(st, page_addr)) return -1;
            if (!previous.empty() && RegisterPage(st, page_addr, previous, true)) {
                page.sites = std::move(previous);
            } else {
                page.stealth = false;
            }
        }
        // An existing or externally owned generation must never be patched
        // by automatic fallback after an arbitrary registration failure.
        return -1;
    }

    page.sites = std::move(next);
    page.stealth = true;
    st.owner[original] = page_addr;
    if (backup) *backup = page.sites.back().tramp;
    LogSite("stealth hooked", reinterpret_cast<void *>(original));
    return 0;
}

int DobbyInstall(State &st, Page &page, uintptr_t page_addr, void *original, void *replace,
                 void **backup, const std::function<void(void *)> &publish) {
    struct Publication {
        void **backup;
        const std::function<void(void *)> &publish;
    } publication{backup, publish};
    int rc = DobbyHookPublished(original, reinterpret_cast<dobby_dummy_func_t>(replace),
        [](void *body, void *data) {
            auto &publication = *static_cast<Publication *>(data);
            if (publication.backup) *publication.backup = body;
            if (publication.publish) publication.publish(body);
        }, &publication);
    if (rc != 0) return rc;
    page.dobby = true;
    page.sites.push_back(
        Site{reinterpret_cast<uintptr_t>(original), reinterpret_cast<uintptr_t>(replace), nullptr,
             false});
    st.owner[reinterpret_cast<uintptr_t>(original)] = page_addr;
    LogSite("Dobby hooked", original);
    return 0;
}

}  // namespace

namespace commposed::native {

static int HookInlineImpl(void *original, void *replace, void **backup,
                          const std::function<void(void *)> &publish) {
    if (!original || !replace) return -1;
    auto &st = S();
    std::lock_guard lock(st.mu);
    auto addr = reinterpret_cast<uintptr_t>(original);
    if (st.owner.contains(addr)) return -1;
    auto page_addr = addr & ~(kStealthPage - 1);
    auto &page = st.pages[page_addr];

#if defined(__aarch64__)
    int stealth = TryStealth(st, page, page_addr, addr, reinterpret_cast<uintptr_t>(replace),
                             backup, publish);
    if (stealth == 0) return 0;
    if (stealth < 0) return -1;
#endif
    return DobbyInstall(st, page, page_addr, original, replace, backup, publish);
}

int HookInline(void *original, void *replace, void **backup) {
    return HookInlineImpl(original, replace, backup, {});
}

bool HookInlinePublished(void *original, void *replace,
                         const std::function<void(void *)> &publish) {
    return HookInlineImpl(original, replace, nullptr, publish) == 0;
}

int UnhookInline(void *original) {
    if (!original) return -1;
    auto &st = S();
    std::lock_guard lock(st.mu);
    auto addr = reinterpret_cast<uintptr_t>(original);
    auto owned = st.owner.find(addr);
    if (owned == st.owner.end()) return DobbyDestroy(original);

    auto page_it = st.pages.find(owned->second);
    if (page_it == st.pages.end()) {
        st.owner.erase(owned);
        return DobbyDestroy(original);
    }
    auto &page = page_it->second;
    auto it = std::find_if(page.sites.begin(), page.sites.end(),
                           [addr](const Site &site) { return site.original == addr; });
    if (it == page.sites.end()) {
        st.owner.erase(owned);
        return DobbyDestroy(original);
    }

    if (!it->stealth) {
        int rc = DobbyDestroy(original);
        if (rc != 0) return rc;
        page.sites.erase(it);
        st.owner.erase(addr);
        page.dobby = std::any_of(page.sites.begin(), page.sites.end(),
                                 [](const Site &site) { return !site.stealth; });
        LogSite("Dobby unhooked", original);
        return 0;
    }

    auto previous = page.sites;
    std::vector<Site> next;
    next.reserve(previous.size());
    Trampoline *tramp = nullptr;
    for (const auto &site : previous) {
        if (site.original == addr) {
            tramp = site.tramp;
            continue;
        }
        next.push_back(site);
    }
    bool restored = false;
    if (next.empty()) {
        restored = UnregisterPage(st, page_it->first);
        if (restored) page.stealth = false;
    } else if (RegisterPage(st, page_it->first, next, true)) {
        restored = true;
        page.sites = next;
    } else {
        // REGISTER rejection preserves the previous kernel generation.
        if (!st.generations.contains(page_it->first)) {
            if (RegisterPage(st, page_it->first, previous, true))
                page.sites = std::move(previous);
            else
                page.stealth = false;
        }
    }

    if (!restored) return -1;
    page.sites.erase(std::remove_if(page.sites.begin(), page.sites.end(),
                                    [addr](const Site &site) { return site.original == addr; }),
                     page.sites.end());
    st.owner.erase(addr);
    FreeTramp(st, tramp);
    LogSite("stealth unhooked", original);
    return 0;
}

}  // namespace commposed::native
