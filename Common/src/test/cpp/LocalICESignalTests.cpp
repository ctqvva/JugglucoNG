// Exercise production LAN signaling and AEAD with a lossy in-process link.
// Only interface enumeration, datagram delivery, and the libjuice boundary
// are substituted. No Rendezvous service participates in these tests.
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <fcntl.h>
#include <net/if.h>
#include <sys/socket.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <functional>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

// Production reads the app files directory from here; empty disables persistence.
std::string_view globalbasedir;
#include "net/ICE/GenerationWatchRetry.hpp"
#include "net/ICE/RendezvousCandidateStream.hpp"
#include "net/ICE/RecoveryWakeLease.hpp"

#ifdef __APPLE__
// Host adapters for Linux APIs used by the included Android implementation.
// Keep the production signaling and encryption code unchanged in this harness.
static ssize_t testGetRandom(void *buffer, size_t length, unsigned int) {
    arc4random_buf(buffer, length);
    return static_cast<ssize_t>(length);
}
static int testSocket(int domain, int type, int protocol) {
    const int fd = ::socket(domain, type, protocol);
    if (fd >= 0 && fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}
#define getrandom testGetRandom
#define socket testSocket
#define SOCK_CLOEXEC 0
#endif

// Access the production receive loop without binding a real Wi-Fi interface.
#define private public
#include "net/ICE/LocalICESignal.hpp"
#undef private

static int testGetIfAddrs(ifaddrs **result);
static void testFreeIfAddrs(ifaddrs *);
static unsigned testIfNameToIndex(const char *);
static int testSetSockOpt(int, int, int, const void *, socklen_t);
static ssize_t testSendTo(int, const void *, size_t, int,
                          const sockaddr *, socklen_t);
#define getifaddrs testGetIfAddrs
#define freeifaddrs testFreeIfAddrs
#define sendto testSendTo
#define if_nametoindex testIfNameToIndex
#define setsockopt testSetSockOpt
#include "net/ICE/LocalICESignal.cpp"
#undef setsockopt
#undef if_nametoindex
#undef sendto
#undef freeifaddrs
#undef getifaddrs
#ifdef __APPLE__
#undef getrandom
#undef socket
#undef SOCK_CLOEXEC
#endif

using namespace std::chrono_literals;

struct Peer {
    // Same first-description-wins rule as ICE.cpp: 1 is LAN, 2 is Rendezvous.
    std::atomic_int winner{0};
    std::atomic_int candidates{0};
    std::atomic_bool gatheringDone{false};
    std::atomic_int gatheringDoneCount{0};
    std::atomic_int restarts{0};
    std::string lastCandidate;
    std::mutex candidateMutex;
};

struct Link {
    std::array<Peer, 2> peers;
    std::array<int, 2> sockets{};
    std::array<int, 2> v6sockets{-1, -1};
    std::atomic_bool blockIPv4{false};
    size_t ipv4Packets{}, ipv6Packets{};
    std::vector<in_addr_t> ipv4Destinations;
    std::atomic_int joins{0}, leaves{0};
    bool failJoin{false};
    std::array<uint8_t, 16> key{};
    std::array<std::unique_ptr<LocalICESignalSession>, 2> sessions;
    std::mutex mutex;
    std::function<bool(int, MessageType)> drop;
    size_t packets{};
    size_t dropped{};
    static inline Link *active{};

    Link(bool ipv4 = true, bool ipv6 = false,
         const char *label = "paired-lan-test") {
        if (socketpair(AF_UNIX, SOCK_DGRAM, 0, sockets.data()) != 0)
            throw std::runtime_error("socketpair failed");
        active = this;
        if (ipv6 && socketpair(AF_UNIX, SOCK_DGRAM, 0, v6sockets.data()) != 0)
            throw std::runtime_error("IPv6 test socketpair failed");
        for (int side = 0; side != 2; ++side) {
            sessions[side] = std::make_unique<LocalICESignalSession>(
                side, nullptr, 1, label, side, key,
                std::string(32, side ? 'b' : 'a'));
            sessions[side]->impl->socketFd = ipv4 ? sockets[side] : -1;
            sessions[side]->impl->multicastFd = v6sockets[side];
            if (!ipv4) close(sockets[side]);
        }
    }

    ~Link() {
        for (auto &session : sessions)
            session->stop();
        active = nullptr;
    }

    void start() {
        for (auto &session : sessions) {
            auto *state = session->impl.get();
            state->receiveThread = std::jthread(
                [state](std::stop_token stop) { state->run(stop); });
        }
    }

    bool confirmed() const {
        return sessions[0]->hasAuthenticatedPeer() &&
               sessions[1]->hasAuthenticatedPeer();
    }

    bool negotiated() const {
        return peers[0].winner == 1 && peers[1].winner == 1;
    }

    void setDrop(std::function<bool(int, MessageType)> filter) {
        std::lock_guard lock(mutex);
        drop = std::move(filter);
    }

    size_t packetCount() {
        std::lock_guard lock(mutex);
        return packets;
    }
};

static int testGetIfAddrs(ifaddrs **result) {
    static sockaddr_in broadcast = [] {
        sockaddr_in value{};
        value.sin_family = AF_INET;
        value.sin_addr.s_addr = htonl(INADDR_BROADCAST);
        return value;
    }();
    static sockaddr_in6 ipv6 = [] {
        sockaddr_in6 value{};
        value.sin6_family = AF_INET6;
        return value;
    }();
    static ifaddrs duplicate = [] {
        ifaddrs value{};
        value.ifa_name = const_cast<char *>("wlan-test");
        value.ifa_flags = IFF_UP | IFF_MULTICAST;
        value.ifa_addr = reinterpret_cast<sockaddr *>(&ipv6);
        return value;
    }();
    static ifaddrs ipv6Interface = [] {
        auto value = duplicate;
        value.ifa_next = &duplicate;
        return value;
    }();
    static ifaddrs interface = [] {
        ifaddrs value{};
        value.ifa_flags = IFF_UP | IFF_BROADCAST;
        value.ifa_addr = reinterpret_cast<sockaddr *>(&broadcast);
        value.ifa_broadaddr = reinterpret_cast<sockaddr *>(&broadcast);
        value.ifa_next = &ipv6Interface;
        return value;
    }();
    *result = &interface;
    return 0;
}

static void testFreeIfAddrs(ifaddrs *) {}

static unsigned testIfNameToIndex(const char *name) {
    return std::string_view(name) == "wlan-test" ? 7 : 0;
}

static int testSetSockOpt(int socket, int level, int option, const void *value, socklen_t length) {
    auto *link = Link::active;
    if (link && (socket == link->v6sockets[0] || socket == link->v6sockets[1]) && level == IPPROTO_IPV6) {
        if (option == IPV6_JOIN_GROUP) {
            ++link->joins;
            if (link->failJoin) return -1;
        }
        if (option == IPV6_LEAVE_GROUP) ++link->leaves;
        return 0;
    }
    return setsockopt(socket, level, option, value, length);
}

static ssize_t testSendTo(int socket, const void *data, size_t length, int flags,
                          const sockaddr *destination, socklen_t addressLength) {
    Link &link = *Link::active;
    const int side = socket == link.sockets[0] || socket == link.v6sockets[0] ? 0 : 1;
    std::vector<uint8_t> plain;
    if (!link.sessions[1 - side]->impl->decryptPacket(
            static_cast<const uint8_t *>(data), length, plain))
        throw std::runtime_error("production packet failed authentication");
    std::lock_guard lock(link.mutex);
    ++link.packets;
    if (destination->sa_family == AF_INET6) {
        const auto &address = *reinterpret_cast<const sockaddr_in6 *>(destination);
        if (addressLength != sizeof(sockaddr_in6) || address.sin6_scope_id != 7 ||
            address.sin6_addr.s6_addr[0] != 0xff || address.sin6_addr.s6_addr[1] != 0x12 ||
            ntohs(address.sin6_port) != link.sessions[side]->impl->port)
            throw std::runtime_error("IPv6 multicast destination is not scoped to the LAN interface");
        ++link.ipv6Packets;
    } else {
        ++link.ipv4Packets;
        link.ipv4Destinations.push_back(
            reinterpret_cast<const sockaddr_in *>(destination)->sin_addr.s_addr);
        if (link.blockIPv4) return static_cast<ssize_t>(length);
    }
    if (link.drop && link.drop(side, static_cast<MessageType>(plain[0]))) {
        ++link.dropped;
        return static_cast<ssize_t>(length); // UDP send succeeds despite loss.
    }
    return send(socket, data, length, flags);
}

bool applyLocalICEDescription(int index, juice_agent_t *, uint64_t,
                              std::string_view description,
                              std::string_view generation) {
    if (description.empty() || generation.size() != 32)
        throw std::runtime_error("invalid description at ICE boundary");
    int expected = 0;
    if (!Link::active->peers[index].winner.compare_exchange_strong(expected, 1))
        return false;
    Link::active->sessions[index]->setAcceptedRemoteDescription(description);
    return true;
}

void applyLocalICECandidate(int index, juice_agent_t *, uint64_t, std::string_view candidate) {
    std::lock_guard lock(Link::active->peers[index].candidateMutex);
    Link::active->peers[index].lastCandidate = candidate;
    ++Link::active->peers[index].candidates;
}

void applyLocalICEGatheringDone(int index, juice_agent_t *, uint64_t) {
    Link::active->peers[index].gatheringDone = true;
    ++Link::active->peers[index].gatheringDoneCount;
}

void localICEPeerGenerationChanged(int index, juice_agent_t *, uint64_t) {
    ++Link::active->peers[index].restarts;
}

void localICEPromotionAvailable(int index, juice_agent_t *, uint64_t) {
    ++Link::active->peers[index].restarts;
}

static void require(bool condition, const char *message) {
    if (!condition)
        throw std::runtime_error(message);
}

static bool waitUntil(const std::function<bool()> &done,
                      std::chrono::milliseconds timeout = 3500ms) {
    const auto deadline = std::chrono::steady_clock::now() + timeout;
    do {
        if (done()) return true;
        std::this_thread::sleep_for(10ms);
    } while (std::chrono::steady_clock::now() < deadline);
    return done();
}

static void recoverLostDescription(int source) {
    Link link;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    std::this_thread::sleep_for(300ms);
    if (source == 1) {
        link.sessions[0]->publishDescription("offer");
        require(waitUntil([&] { return link.peers[1].winner == 1; }),
                "answerer did not receive the offer");
    }
    // Hello exchange is complete. Lose both immediate copies of the SDP.
    link.setDrop([source, remaining = 2](int side, MessageType type) mutable {
        return side == source && type == MessageType::Description && remaining-- > 0;
    });
    link.sessions[source]->publishDescription(source ? "answer" : "offer");
    require(waitUntil([&] { return link.peers[1 - source].winner == 1; }),
            "lost description never retransmitted after authenticated Hello");
    if (source == 0)
        link.sessions[1]->publishDescription("answer");
    require(waitUntil([&] { return link.negotiated(); }),
            "offer/answer exchange did not finish after packet loss");
    require(link.peers[0].restarts == 0 && link.peers[1].restarts == 0,
            "recovery must not require a generation restart");
    link.setDrop({});
}

static void recoverSnapshotFromConnectedPeer() {
    Link link;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    link.setDrop([](int side, MessageType type) {
        return side == 0 && (type == MessageType::Candidate ||
                            type == MessageType::GatheringDone);
    });
    link.sessions[0]->publishDescription("offer");
    link.sessions[1]->publishDescription("answer");
    require(waitUntil([&] { return link.negotiated(); }), "description exchange failed");
    link.sessions[0]->publishCandidate("candidate");
    link.sessions[0]->publishGatheringDone();
    // One side can reach connected before the other has all signaling data.
    link.sessions[0]->markConnected();
    std::this_thread::sleep_for(1200ms);
    link.setDrop({});
    require(waitUntil([&] {
        return link.peers[1].candidates > 0 && link.peers[1].gatheringDone;
    }), "connected peer did not repair lost candidate/gathering completion");
}

// Connected, the multicast lock only lets every LAN multicast wake the phone.
// It goes once the peer's address is confirmed: signaling then also travels by
// unicast, which the Wi-Fi filter passes, and the address survives a restart.
static void connectedPeerDropsMulticastLockButStaysReachable() {
    char directory[] = "/tmp/juggluco-local-ice-XXXXXX";
    if (!mkdtemp(directory)) throw std::runtime_error("mkdtemp failed");
    globalbasedir = directory;
    const char *label = "unicast-reach-test";
    const in_addr_t peerAddress = htonl(0xC0000207); // 192.0.2.7
    const in_addr_t replayAddress = htonl(0xC0000242); // 192.0.2.66
    auto from = [](in_addr_t address) {
        sockaddr_storage source{};
        auto &ipv4 = reinterpret_cast<sockaddr_in &>(source);
        ipv4.sin_family = AF_INET;
        ipv4.sin_addr.s_addr = address;
        return source;
    };
    auto sentTo = [](Link &link, in_addr_t address) {
        std::lock_guard lock(link.mutex);
        return std::find(link.ipv4Destinations.begin(), link.ipv4Destinations.end(),
                         address) != link.ipv4Destinations.end();
    };
    auto clearSent = [](Link &link) {
        std::lock_guard lock(link.mutex);
        link.ipv4Destinations.clear();
    };
    {
        Link link(true, false, label);
        auto *answerer = link.sessions[1]->impl.get();
        answerer->multicastLockHeld = true;
        link.sessions[1]->markConnected();
        require(answerer->multicastLockHeld,
                "dropped the lock with no direct way to reach the peer");

        // Connected to the peer at .7 before hearing it on the LAN: ask it.
        link.sessions[1]->markConnected("192.0.2.7:47560 Host");
        require(answerer->multicastLockHeld, "dropped the lock before the peer answered");
        answerer->probeRoute(std::chrono::steady_clock::now());
        require(sentTo(link, peerAddress), "no Hello sent to the ICE-verified peer");

        // An authenticated, current packet replayed from elsewhere is not the peer.
        const auto replay = from(replayAddress);
        auto replayed = link.sessions[0]->impl->makePacket(
            MessageType::Candidate, "candidate", std::string(32, 'b'));
        answerer->handlePacket(replayed.data(), replayed.size(), &replay);
        require(!answerer->peerConfirmedHere(), "trusted a replay's source address");
        require(answerer->multicastLockHeld, "a replay dropped the lock");

        const auto peer = from(peerAddress);
        auto stale = link.sessions[0]->impl->makePacket(
            MessageType::Hello, {}, std::string(32, 'c'));
        answerer->handlePacket(stale.data(), stale.size(), &peer);
        require(!answerer->peerConfirmedHere(), "confirmed from a stale echo");
        require(answerer->multicastLockHeld, "a stale echo dropped the lock");

        auto fresh = link.sessions[0]->impl->makePacket(
            MessageType::Hello, {}, std::string(32, 'b'));
        answerer->handlePacket(fresh.data(), fresh.size(), &peer);
        require(answerer->peerConfirmedHere(), "peer address not confirmed");
        require(!answerer->multicastLockHeld, "connected peer kept the multicast lock");
        require(loadPeerAddress(label) && loadPeerAddress(label)->s_addr == peerAddress,
                "confirmed address not saved");

        clearSent(link);
        answerer->sendPacket(MessageType::Hello);
        require(sentTo(link, peerAddress), "signaling not sent to the peer directly");
        std::lock_guard lock(link.mutex);
        require(std::find_if(link.ipv4Destinations.begin(), link.ipv4Destinations.end(),
                             [&](in_addr_t a) { return a != peerAddress; }) !=
                    link.ipv4Destinations.end(),
                "broadcast discovery was dropped");
    }
    {
        // After a restart the saved address is used to reach the peer at once,
        // but proves nothing about this network.
        Link restarted(true, false, label);
        auto *answerer = restarted.sessions[1]->impl.get();
        answerer->sendPacket(MessageType::Hello);
        require(sentTo(restarted, peerAddress), "saved peer address not used after restart");
        answerer->multicastLockHeld = true;
        restarted.sessions[1]->markConnected("fe80::1%wlan0:47560");
        require(answerer->multicastLockHeld, "IPv6-only connection dropped the lock");
        restarted.sessions[1]->markConnected("192.0.2.7:47560");
        require(answerer->multicastLockHeld,
                "a saved address alone dropped the lock");
        const auto peer = from(peerAddress);
        auto fresh = restarted.sessions[0]->impl->makePacket(
            MessageType::Hello, {}, std::string(32, 'b'));
        answerer->handlePacket(fresh.data(), fresh.size(), &peer);
        require(!answerer->multicastLockHeld,
                "confirmed peer did not let the lock go");
    }
    require(selectedIPv4("::ffff:192.0.2.7:1") == peerAddress, "v4-mapped address not read");
    require(!selectedIPv4("[fe80::1]:1") && !selectedIPv4("?") && !selectedIPv4(""),
            "non-IPv4 selected address accepted");
    const auto path = peerAddressPath(label);
    unlink(path.c_str());
    rmdir(directory);
    globalbasedir = {};
}

// The selected address can come late or change between connected and completed,
// and a confirming reply can be lost: none of it may leave a phone stuck.
static void connectedRouteIsConfirmedAndFollowed() {
    char directory[] = "/tmp/juggluco-local-ice-XXXXXX";
    if (!mkdtemp(directory)) throw std::runtime_error("mkdtemp failed");
    globalbasedir = directory;
    const char *label = "route-follow-test";
    const in_addr_t first = htonl(0xC0000207);  // 192.0.2.7
    const in_addr_t second = htonl(0xC0000208); // 192.0.2.8
    Link link(true, false, label);
    auto *answerer = link.sessions[1]->impl.get();
    answerer->multicastLockHeld = true;
    auto echoFrom = [&](in_addr_t address) {
        sockaddr_storage source{};
        auto &ipv4 = reinterpret_cast<sockaddr_in &>(source);
        ipv4.sin_family = AF_INET;
        ipv4.sin_addr.s_addr = address;
        auto packet = link.sessions[0]->impl->makePacket(
            MessageType::Hello, {}, std::string(32, 'b'));
        answerer->handlePacket(packet.data(), packet.size(), &source);
    };
    auto clearSent = [&] {
        std::lock_guard lock(link.mutex);
        link.ipv4Destinations.clear();
    };
    auto sends = [&](in_addr_t address) {
        std::lock_guard lock(link.mutex);
        return std::count(link.ipv4Destinations.begin(), link.ipv4Destinations.end(), address);
    };

    // The address arrives after connected: the echo already heard counts.
    echoFrom(first);
    link.sessions[1]->markConnected();
    require(answerer->multicastLockHeld, "lock dropped with no selected address");
    link.sessions[1]->markConnected("192.0.2.7:47560");
    require(!answerer->multicastLockHeld, "late selected address kept the lock");

    // A failed lookup says nothing about the confirmed route.
    link.sessions[1]->markConnected();
    require(!answerer->multicastLockHeld && answerer->peerConfirmedHere(),
            "an unknown address undid the confirmation");

    // The route moves: confirmation goes with it, and the lock comes back.
    link.sessions[1]->markConnected("192.0.2.8:47560");
    require(!answerer->peerConfirmedHere(), "confirmation outlived its route");
    require(answerer->multicastLockHeld, "unconfirmed route without the lock");
    require(loadPeerAddress(label)->s_addr == first, "saved an unconfirmed route");

    // Probes keep the reply limit in mind, stop when spent, and need no echo...
    clearSent();
    auto now = std::chrono::steady_clock::now();
    answerer->probeRoute(now);
    answerer->probeRoute(now + routeProbeInterval / 2);
    require(sends(second) == 2, "probe not paced");
    require(sends(first) == 2, "previous address no longer tried");
    for (int probe = 0; probe != routeProbes * 2; ++probe) {
        now += routeProbeInterval;
        answerer->probeRoute(now);
    }
    require(sends(second) == 2 * routeProbes, "probing is not bounded");

    // ...but the same route reported again does not restart them.
    link.sessions[1]->markConnected("192.0.2.8:47560");
    answerer->probeRoute(now + routeProbeInterval);
    require(sends(second) == 2 * routeProbes, "completed restarted spent probes");

    echoFrom(second);
    require(answerer->peerConfirmedHere() && !answerer->multicastLockHeld,
            "new route not confirmed by its echo");
    require(loadPeerAddress(label)->s_addr == second, "new route not saved");

    // Over TURN nothing direct is left to confirm.
    link.sessions[1]->markConnected("relay");
    require(!answerer->peerConfirmedHere() && answerer->multicastLockHeld,
            "a relayed route kept the confirmation");
    clearSent();
    answerer->probeRoute(now + routeProbeInterval * 2);
    require(sends(first) == 0 && sends(second) == 0, "probing a relayed route");

    // Back on an address already heard from: no need to ask.
    link.sessions[1]->markConnected("192.0.2.7:47560");
    require(answerer->peerConfirmedHere() && !answerer->multicastLockHeld,
            "known echo source not confirmed on the route back");
    clearSent();
    answerer->probeRoute(now + routeProbeInterval * 3);
    require(sends(first) == 0, "probing a confirmed route");

    // An answered probe ends the remaining ones.
    const in_addr_t third = htonl(0xC0000209); // 192.0.2.9
    link.sessions[1]->markConnected("192.0.2.9:47560");
    answerer->probeRoute(now + routeProbeInterval * 4);
    require(sends(third) == 2, "new route not probed");
    echoFrom(third);
    require(answerer->peerConfirmedHere(), "answered probe did not confirm");
    answerer->probeRoute(now + routeProbeInterval * 5);
    require(sends(third) == 2, "kept probing after the answer");

    const auto path = peerAddressPath(label);
    unlink(path.c_str());
    rmdir(directory);
    globalbasedir = {};
}

// The route is reported on libjuice's thread while echoes arrive on the receive
// thread. Whatever the order, the lock must end up matching the confirmation.
static void multicastLockFollowsConcurrentRouteChanges() {
    Link link;
    auto *answerer = link.sessions[1]->impl.get();
    answerer->multicastLockHeld = true;
    std::atomic_int started{0}, ready{0}, finished{0}, delay{0};
    std::atomic_bool done{false};
    sockaddr_storage source{};
    auto spin = [](int count) {
        for (volatile int i = 0; i < count; i = i + 1) {}
    };
    std::thread receiver([&] {
        for (int seen = 1;; ++seen) {
            while (started < seen)
                if (done) return;
            ++ready;
            while (ready < 2) {}
            spin(delay);
            answerer->noteEchoSource(source);
            ++finished;
        }
    });
    bool agreed = true;
    for (int round = 1; agreed && round <= 300000; ++round) {
        const in_addr_t host = htonl(0x0A000000 | (round * 2 + 1));
        const in_addr_t next = htonl(0x0A000000 | (round * 2 + 2));
        // Even rounds race an echo with its route being reported. Odd rounds
        // race the echo confirming a route with the route moving on.
        const bool moveOn = round % 2 != 0;
        if (moveOn) answerer->connectedTo(host);
        source = {};
        auto &ipv4 = reinterpret_cast<sockaddr_in &>(source);
        ipv4.sin_family = AF_INET;
        ipv4.sin_addr.s_addr = host;
        delay = (round / 2) % 64;
        ready = 0;
        finished = 0;
        ++started;
        ++ready;
        while (ready < 2) {}
        answerer->connectedTo(moveOn ? next : host);
        while (finished < 1) {}
        agreed = answerer->multicastLockHeld == !answerer->peerConfirmedHere();
    }
    done = true;
    receiver.join();
    require(agreed, "multicast lock disagrees with the confirmed route");
}

static void noTrafficAfterBothConnected() {
    Link link;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    link.sessions[0]->publishDescription("offer");
    link.sessions[1]->publishDescription("answer");
    require(waitUntil([&] { return link.negotiated(); }), "description exchange failed");
    for (auto &session : link.sessions) session->markConnected();
    std::this_thread::sleep_for(300ms); // Drain already queued datagrams.
    const size_t before = link.packetCount();
    std::this_thread::sleep_for(1300ms);
    require(link.packetCount() == before, "connected peers keep broadcasting");
}

static void rendezvousWinnerIsPreserved(bool dualStack = false) {
    Link link(true, dualStack);
    for (auto &peer : link.peers) peer.winner = 2;
    link.sessions[0]->publishDescription("offer");
    link.sessions[1]->publishDescription("answer");
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    std::this_thread::sleep_for(1200ms);
    for (const auto &peer : link.peers) {
        require(peer.winner == 2, "LAN replaced the accepted Rendezvous description");
        require(peer.restarts == 0, "LAN retry restarted the Rendezvous generation");
    }
    require(link.packetCount() < 100, "Hello replies create an unbounded echo loop");
}

static void lateHelloDoesNotStartAReplyLoop(bool rendezvous = false) {
    Link link;
    if (rendezvous)
        for (auto &peer : link.peers) peer.winner = 2;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    link.sessions[0]->publishDescription("offer");
    link.sessions[1]->publishDescription("answer");
    if (!rendezvous)
        require(waitUntil([&] { return link.negotiated(); }), "description exchange failed");
    for (auto &session : link.sessions) session->markConnected();
    std::this_thread::sleep_for(1300ms);
    std::atomic_int replyHellos{0};
    std::atomic_int replyDescriptions{0};
    link.setDrop([&](int side, MessageType type) {
        if (side == 1 && type == MessageType::Hello) ++replyHellos;
        if (side == 1 && type == MessageType::Description) ++replyDescriptions;
        return false;
    });
    link.sessions[0]->impl->sendPacket(MessageType::Hello);
    const bool replied = waitUntil([&] { return replyDescriptions > 0; });
    link.setDrop({});
    require(replied, "late retry did not receive saved signaling data");
    require(replyHellos == 0, "confirmed reply solicits another Hello reply");
    for (const auto &peer : link.peers) {
        require(peer.winner == (rendezvous ? 2 : 1), "late LAN retry changed the winning channel");
        require(peer.restarts == 0, "late LAN retry renegotiated an existing connection");
    }
}

static void candidateRetriesDoNotAccumulateBeforeDescription() {
    Link link;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    for (int repeat = 0; repeat != 20; ++repeat)
        link.sessions[0]->publishCandidate("same candidate");
    std::this_thread::sleep_for(1200ms);
    {
        std::lock_guard lock(link.sessions[1]->impl->stateMutex);
        require(link.sessions[1]->impl->pendingRemoteGenerations.size() == 1 &&
                    link.sessions[1]->impl->pendingRemoteGenerations.front().candidates.size() == 1,
                "retries accumulate duplicate candidates while waiting for SDP");
    }
    link.sessions[0]->publishDescription("offer");
    require(waitUntil([&] { return link.peers[1].candidates > 0; }),
            "buffered candidate was lost when the description arrived");
}

static void invalidDescriptionsAreRejected() {
    Link link;
    auto packet = link.sessions[0]->impl->makePacket(MessageType::Description, "offer", "");
    link.sessions[1]->impl->handlePacket(packet.data(), packet.size());
    require(link.peers[1].winner == 0, "description without a generation echo was accepted");
    packet = link.sessions[0]->impl->makePacket(
        MessageType::Description, "offer", std::string(32, 'c'));
    link.sessions[1]->impl->handlePacket(packet.data(), packet.size());
    require(link.peers[1].winner == 0, "description echoing another session was accepted");
    packet = link.sessions[0]->impl->makePacket(
        MessageType::Description, "offer", std::string(32, 'b'));
    packet.back() ^= 1;
    link.sessions[1]->impl->handlePacket(packet.data(), packet.size());
    require(link.peers[1].winner == 0 && !link.sessions[1]->hasAuthenticatedPeer(),
            "tampered description authenticated or changed the connection");
}

static void connectedPromotionProbesStillReachOfferer() {
    Link link;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    for (auto &session : link.sessions) session->markConnected();
    // The production ICE boundary decides whether the route is TURN. Here we
    // verify both probe directions still dispatch to the offerer, never side 1.
    require(link.sessions[1]->requestPromotionProbe(), "answerer probe failed");
    require(waitUntil([&] { return link.peers[0].restarts > 0; }),
            "answerer probe did not reach offerer");
    std::this_thread::sleep_for(300ms);
    const int before = link.peers[0].restarts;
    require(link.sessions[0]->requestPromotionProbe(), "offerer probe failed");
    require(waitUntil([&] { return link.peers[0].restarts > before; }),
            "authenticated probe acknowledgement did not reach offerer");
    require(link.peers[1].restarts == 0, "probe restarted the answerer independently");
}

static void exchangeIPv6Candidate(bool ipv4, bool ipv6, bool blockIPv4 = false) {
    Link link(ipv4, ipv6);
    link.blockIPv4 = blockIPv4;
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "peers did not authenticate");
    link.sessions[0]->publishDescription("offer");
    link.sessions[1]->publishDescription("answer");
    require(waitUntil([&] { return link.negotiated(); }), "LAN descriptions not exchanged");
    const std::string candidate = "candidate:1 1 UDP 2122260223 2001:db8::42 45678 typ host";
    link.sessions[0]->publishCandidate(candidate);
    require(waitUntil([&] { return link.peers[1].candidates > 0; }), "IPv6 candidate was not delivered");
    {
        std::lock_guard lock(link.peers[1].candidateMutex);
        require(link.peers[1].lastCandidate == candidate, "IPv6 candidate changed in transit");
    }
    for (auto &session : link.sessions) session->markConnected();
    std::this_thread::sleep_for(300ms);
    const auto before = link.packetCount();
    std::this_thread::sleep_for(1300ms);
    require(link.packetCount() == before, "connected peers keep multicasting");
    std::lock_guard lock(link.mutex);
    require(!ipv4 || link.ipv4Packets > 0, "IPv4 discovery was removed");
    require(!ipv6 || link.ipv6Packets > 0, "IPv6 discovery was not exercised");
    require(ipv4 || link.ipv4Packets == 0, "IPv6-only case depended on IPv4");
}

static void multicastMembershipRetryAndDeduplication() {
    Link link(false, true);
    auto &state = *link.sessions[0]->impl;
    link.failJoin = true;
    state.refreshMemberships();
    require(state.joinedInterfaces.empty(), "failed join recorded as successful");
    link.failJoin = false;
    state.refreshMemberships();
    require(state.joinedInterfaces == std::vector<unsigned>{7}, "interface addresses were not deduplicated");
    const int before = link.joins;
    state.refreshMemberships();
    require(link.joins == before, "unchanged membership joined repeatedly");
    const auto group = multicastGroup("paired-lan-test");
    require(group.s6_addr[1] == 0x12 && (group.s6_addr[12] & 0x80),
            "group is not transient link-local with a dynamic group ID");
    const auto otherGroup = multicastGroup("another-pair");
    require(std::memcmp(&group, &otherGroup, sizeof(group)) != 0,
            "different pairs use identical groups");
}

static const std::string oldOffer = "a=ice-ufrag:old1\r\na=ice-pwd:old-password\r\n";
static const std::string newOffer = "a=ice-ufrag:new1\r\na=ice-pwd:new-password\r\n";

static void replacementOfferWithoutLanHistory(bool ipv4, bool ipv6) {
    Link link(ipv4, ipv6);
    // The receiver's current offer arrived via Rendezvous while off-LAN.
    // Sender has since created a replacement agent. No receiver UI or
    // connectivity callback participates in recognizing the replacement.
    link.peers[1].winner = 2;
    link.sessions[1]->setAcceptedRemoteDescription(oldOffer);
    link.sessions[1]->markConnected();
    require(!link.sessions[1]->hasAuthenticatedPeer(), "unexpected prior LAN peer");
    link.sessions[0]->publishDescription(newOffer);
    link.start();
    require(waitUntil([&] { return link.peers[1].restarts > 0; }),
            "receiver ignored replacement offer without prior LAN history");
    require(link.sessions[1]->hasAuthenticatedPeer(), "restart preceded authentication");
    require(link.peers[0].restarts == 0, "replacement offer restarted its own sender");
    require(link.peers[1].winner == 2, "new SDP was mixed into the old ICE agent");
}

static void firstLanContactPreservesAcceptedCredentials() {
    Link link;
    link.peers[1].winner = 2;
    link.sessions[1]->setAcceptedRemoteDescription(oldOffer);
    link.sessions[1]->markConnected();
    // Same ICE session, different line endings and additional trickled data.
    link.sessions[0]->publishDescription(
        "a=ice-pwd:old-password\na=ice-ufrag:old1\na=candidate:extra\n");
    link.start();
    require(waitUntil([&] { return link.confirmed(); }), "first LAN contact failed");
    std::this_thread::sleep_for(1200ms);
    require(link.peers[1].restarts == 0 && link.peers[1].winner == 2,
            "first LAN contact replaced a healthy Rendezvous connection");
}

static void replacementOffersRequireAuthenticatedCompleteCredentials() {
    Link link;
    link.peers[1].winner = 2;
    link.sessions[1]->setAcceptedRemoteDescription(oldOffer);
    link.sessions[1]->markConnected();
    auto deliver = [&](std::string_view offer, std::string_view echo, bool tamper = false) {
        auto packet = link.sessions[0]->impl->makePacket(MessageType::Description, offer, echo);
        if (tamper) packet.back() ^= 1;
        link.sessions[1]->impl->handlePacket(packet.data(), packet.size());
    };
    const std::string echo(32, 'b');
    deliver(newOffer, "");
    deliver(newOffer, std::string(32, 'c'));
    deliver(newOffer, echo, true);
    deliver("a=ice-ufrag:new1\r\n", echo);
    deliver("a=ice-ufrag:new1\na=ice-pwd:\n", echo);
    deliver(newOffer + "a=ice-ufrag:duplicate\r\n", echo);
    deliver("a=ice-ufrag:new1\na=ice-pwd:invalid password\n", echo);
    require(link.peers[1].restarts == 0 && link.peers[1].winner == 2,
            "invalid or unconfirmed replacement offer interrupted the old agent");
    deliver(newOffer, echo);
    require(link.peers[1].restarts == 1, "valid replacement was not recognized");
}

static void changedAnswerDoesNotRestartOfferer() {
    Link link;
    link.peers[0].winner = 2;
    link.sessions[0]->setAcceptedRemoteDescription(oldOffer);
    auto packet = link.sessions[1]->impl->makePacket(
        MessageType::Description, newOffer, std::string(32, 'a'));
    link.sessions[0]->impl->handlePacket(packet.data(), packet.size());
    require(link.peers[0].restarts == 0 && link.peers[0].winner == 2,
            "answerer independently replaced the offerer");
}

static void generationWatchRetriesPastLongOutages() {
    int requests = 0;
    std::vector<int> delays;
    runGenerationWatchRequests([] { return true; }, [&] {
        ++requests;
        if (requests == 1001) return GenerationWatchResult::Continue;
        if (requests == 1003) return GenerationWatchResult::Stop;
        return GenerationWatchResult::Retry;
    }, [&](int seconds) { delays.push_back(seconds); return true; });
    require(requests == 1003 && delays.size() == 1001,
            "watcher gave up before service recovery or retried a terminal result");
    require(delays[0] == 2 && delays[1] == 4 && delays[2] == 8 && delays[3] == 16,
            "retry delay does not back off");
    for (size_t i = 4; i < 1000; ++i)
        require(delays[i] == 30, "retry delay does not remain bounded");
    require(delays.back() == 2, "successful response did not reset backoff");
}

static void generationWatchCancellationStopsRetries() {
    bool active = true;
    int requests = 0, waits = 0;
    runGenerationWatchRequests([&] { return active; }, [&] {
        ++requests;
        return GenerationWatchResult::Retry;
    }, [&](int) { ++waits; active = false; return false; });
    require(requests == 1 && waits == 1, "cancellation during backoff sent more requests");
    active = true;
    requests = waits = 0;
    runGenerationWatchRequests([&] { return active; }, [&] {
        ++requests;
        active = false; // Session was replaced while HTTP was in flight.
        return GenerationWatchResult::Retry;
    }, [&](int) { ++waits; return true; });
    require(requests == 1 && waits == 0, "stale HTTP response entered backoff");
    requests = 0;
    runGenerationWatchRequests([] { return false; }, [&] {
        ++requests;
        return GenerationWatchResult::Continue;
    }, [](int) { return true; });
    require(requests == 0, "disabled watcher made an HTTP request");
}

static std::vector<char> candidateReply(std::string_view candidate) {
    std::vector<char> body(sizeof(uint32_t), 0);
    body.insert(body.end(), candidate.begin(), candidate.end());
    body.push_back('\0');
    return body;
}

static void emptyRepliesDoNotFinishPendingCandidates() {
    int requests = 0, waits = 0, pending = 0;
    bool connected = false;
    std::vector<std::string> accepted;
    const std::string candidates[] = {
        "a=candidate:1 1 UDP 2116026367 192.168.0.106 40000 typ host",
        "a=candidate:2 1 UDP 1679818239 198.51.100.2 40000 typ srflx raddr 0.0.0.0 rport 0",
        "a=candidate:3 1 UDP 2096383 203.0.113.4 40001 typ relay raddr 0.0.0.0 rport 0",
    };
    const auto result = readRendezvousCandidates([] { return true; },
        [&] { return connected; }, [&] {
            ++requests;
            // Replay the captured ordering, including enough virtual elapsed
            // time to exceed the old prematurely completed attempt's deadline.
            if (requests <= 50)
                return std::pair{requests % 2 ? std::vector<char>{'{', '}', '\n'} :
                                              candidateReply(""), 200};
            if (requests <= 53) return std::pair{candidateReply(candidates[requests - 51]), 200};
            return std::pair{std::vector<char>{'{', '}'}, 200};
        }, [&](std::string_view candidate) {
            accepted.emplace_back(candidate);
            if (accepted.size() == 3) connected = true;
            return true;
        }, [&](int seconds) { require(seconds == 2, "empty response busy-looped"); ++waits; return true; },
        [&](size_t) { ++pending; });
    require(result == CandidateStreamResult::ConnectedEnd && requests == 54 &&
            waits == 50 && pending == 50, "empty reply prematurely finished candidate stream");
    require(accepted == std::vector<std::string>(std::begin(candidates), std::end(candidates)),
            "late host/reflexive/TURN candidates were lost");
}

static void candidateReaderStopsOnCancellationAndStaleResponse() {
    bool active = true;
    int requests = 0, accepted = 0, waits = 0;
    auto result = readRendezvousCandidates([&] { return active; }, [] { return false; }, [&] {
        ++requests;
        return std::pair{std::vector<char>{}, 200};
    }, [&](std::string_view) { ++accepted; return true; }, [&](int) {
        ++waits; active = false; return false;
    }, [](size_t) {});
    require(result == CandidateStreamResult::Cancelled && requests == 1 && waits == 1,
            "cancelled pending reader continued polling");
    active = true;
    result = readRendezvousCandidates([&] { return active; }, [] { return true; }, [&] {
        active = false; // Old HTTP response finishes after session replacement.
        return std::pair{candidateReply("a=candidate:old"), 200};
    }, [&](std::string_view) { ++accepted; return true; }, [](int) { return true; }, [](size_t) {});
    require(result == CandidateStreamResult::Cancelled && accepted == 0,
            "stale response altered replacement agent");
}

static void connectedCandidateReaderPreservesLegacyCompletion() {
    int requests = 0, accepted = 0;
    const auto result = readRendezvousCandidates([] { return true; }, [] { return true; }, [&] {
        ++requests;
        return std::pair{requests == 1 ? candidateReply("a=candidate:late-relay") :
                                       std::vector<char>{'{', '}'}, 200};
    }, [&](std::string_view) { ++accepted; return true; }, [](int) {
        throw std::runtime_error("connected completion unnecessarily waited"); return false;
    }, [](size_t) {});
    require(result == CandidateStreamResult::ConnectedEnd && accepted == 1 && requests == 2,
            "connected reader dropped queued candidates or ignored legacy end");
}

static void candidateReaderErrorsRemainBounded() {
    int requests = 0, waits = 0;
    const auto result = readRendezvousCandidates([] { return true; }, [] { return false; }, [&] {
        ++requests;
        return std::pair{std::vector<char>{}, requests % 2 ? 400 : -1};
    }, [](std::string_view) { return true; }, [&](int seconds) {
        require(seconds == (requests % 2 ? 2 : 10), "HTTP error backoff changed");
        ++waits; return true;
    }, [](size_t) {});
    require(result == CandidateStreamResult::Unavailable && requests == 5 && waits == 4,
            "failed stream never returned for session recovery");
}

static void candidateBodiesAreBoundedBeforeIceParsing() {
    require(!rendezvousCandidate(std::vector<char>{'{', '}'}), "empty JSON parsed as candidate");
    auto body = candidateReply("a=candidate:valid");
    require(rendezvousCandidate(body) == "a=candidate:valid", "valid candidate rejected");
    body.pop_back();
    require(!rendezvousCandidate(body), "unterminated candidate accepted");
    body = candidateReply("not-a-candidate");
    require(!rendezvousCandidate(body), "unrelated payload accepted");
    body = candidateReply("a=candidate:valid");
    body.insert(body.end() - 1, '\0');
    require(!rendezvousCandidate(body), "embedded NUL accepted");
    require(!legacyEmptyCandidateReply(body), "malformed candidate was treated as legacy completion");
    int requests = 0;
    const auto result = readRendezvousCandidates([] { return true; }, [] { return true; }, [&] {
        ++requests;
        return std::pair{body, 200};
    }, [](std::string_view) { throw std::runtime_error("malformed candidate reached ICE"); return false; },
       [](int) { return true; }, [](size_t) {});
    require(result == CandidateStreamResult::Unavailable && requests == 5,
            "malformed HTTP 200 completed a connected checklist");
}

static void lateCandidateRejectionCannotReplaceConnectedTransport() {
    std::atomic_bool endConnect{false};
    bool current = true;
    bool connected = false;
    const auto rejectedCandidate = [&] {
        return claimIceRestart(endConnect, IceRestartScope::BeforeTransportConnected,
                               [&] { return current; }, [&] { return connected; });
    };
    // A PUT begins while connecting; the 400 arrives after nomination.
    connected = true;
    require(!rejectedCandidate() && !endConnect, "late 400 tore down a live ICE transport");
    connected = false;
    current = false;
    require(!rejectedCandidate() && !endConnect, "stale 400 altered a new generation");
    current = true;
    require(rejectedCandidate() && endConnect, "pre-connect rejection no longer recovers");
    require(!rejectedCandidate(), "restart already in progress was claimed again");
    endConnect = false;
    connected = true;
    require(claimIceRestart(endConnect, IceRestartScope::AnyState,
                            [] { return true; }, [&] { return connected; }),
            "explicit peer/network replacement was accidentally disabled");
}

static uint64_t wakeAcquires = 0, wakeReleases = 0;
static uint64_t testAcquireWake() { return ++wakeAcquires; }
static void testReleaseWake(uint64_t) { ++wakeReleases; }

static void recoveryWakeSpansReplacementWithoutRetryRenewal() {
    wakeAcquires = wakeReleases = 0;
    RecoveryWakeLease lease(testAcquireWake, testReleaseWake);
    require(lease.restart(7, true, [] { return true; }), "restart refused");
    lease.connected(7); // Late callback from the agent being replaced.
    require(wakeReleases == 0, "old agent released replacement wake lease");
    lease.restart(8, false, [] { return true; });
    lease.restart(9, true, [] { return true; });
    require(wakeAcquires == 1, "retry or overlapping peer change renewed timeout");
    lease.connected(10);
    require(wakeReleases == 1, "replacement success did not release wake lease");
    lease.cancel();
    require(wakeReleases == 1, "lease released twice");
}

static void recoveryWakeRejectsStaleAndUnprotectedRequests() {
    wakeAcquires = wakeReleases = 0;
    RecoveryWakeLease lease(testAcquireWake, testReleaseWake);
    require(!lease.restart(7, true, [] { return false; }), "stale restart accepted");
    lease.restart(7, false, [] { return true; });
    require(wakeAcquires == 0, "stale or ordinary retry acquired wake lease");
    lease.restart(8, true, [] { return true; });
    lease.cancel();
    require(wakeAcquires == 1 && wakeReleases == 1, "cancellation leaked lease");
    lease.restart(9, true, [] { return true; });
    lease.connected(8);
    require(wakeAcquires == 2 && wakeReleases == 1,
            "stale completion released the newer recovery lease");
    lease.connected(10);
    require(wakeReleases == 2, "new recovery success leaked lease");
}

static void duplicateAndPostGatheringCandidatesAreIgnored() {
    Link link;
    auto *offerer = link.sessions[0]->impl.get();
    auto *answerer = link.sessions[1]->impl.get();
    const std::string offererGen(32, 'a');

    auto deliver = [&](MessageType type, std::string_view payload,
                       std::string_view senderGen) {
        const auto savedGen = answerer->localGeneration;
        answerer->localGeneration.assign(senderGen);
        auto packet = answerer->makePacket(type, payload, offererGen);
        answerer->localGeneration = savedGen;
        offerer->handlePacket(packet.data(), packet.size());
    };

    const std::string firstPeerGen(32, 'b');
    const std::string secondPeerGen(32, 'c');
    // Interleaved candidates from another generation must neither discard the
    // accepted generation's pending candidates nor leak into the accepted peer.
    deliver(MessageType::Candidate, "a=candidate:1", firstPeerGen);
    deliver(MessageType::Candidate, "a=candidate:stale", secondPeerGen);
    deliver(MessageType::Description, "answer-1", firstPeerGen);
    require(link.peers[0].winner == 1, "answer description was not accepted");
    require(link.peers[0].candidates == 1, "buffered candidate for accepted peer was lost or leaked");
    {
        std::lock_guard lock(link.peers[0].candidateMutex);
        require(link.peers[0].lastCandidate == "a=candidate:1",
                "wrong generation's pending candidate was applied");
    }
    {
        std::lock_guard lock(offerer->stateMutex);
        require(offerer->pendingRemoteGenerations.empty(),
                "unaccepted pending generations were not cleared after description acceptance");
    }

    // Retransmitted candidate from the same generation is deduplicated.
    deliver(MessageType::Candidate, "a=candidate:1", firstPeerGen);
    require(link.peers[0].candidates == 1, "duplicate candidate was re-applied to libjuice");

    // New unique candidate before GatheringDone is still applied.
    deliver(MessageType::Candidate, "a=candidate:2", firstPeerGen);
    require(link.peers[0].candidates == 2, "new unique candidate was dropped");

    // Candidate from a different answerer generation is ignored.
    deliver(MessageType::Candidate, "a=candidate:foreign", secondPeerGen);
    require(link.peers[0].candidates == 2, "foreign generation candidate leaked into active agent");

    // GatheringDone is applied once; duplicate candidates are ignored while
    // an unseen candidate from the accepted generation (e.g. reordered or
    // recovered on retry) is still delivered once.
    deliver(MessageType::GatheringDone, {}, firstPeerGen);
    deliver(MessageType::GatheringDone, {}, firstPeerGen);
    deliver(MessageType::GatheringDone, {}, secondPeerGen);
    deliver(MessageType::Candidate, "a=candidate:1", firstPeerGen);
    deliver(MessageType::Candidate, "a=candidate:3", firstPeerGen);
    deliver(MessageType::Candidate, "a=candidate:3", firstPeerGen);
    deliver(MessageType::Candidate, "a=candidate:foreign2", secondPeerGen);
    require(link.peers[0].gatheringDoneCount == 1, "GatheringDone was applied more than once");
    require(link.peers[0].candidates == 3, "unseen recovered candidate was lost or duplicates were re-applied");
}

static void answererGenerationChurnUsesRateLimitedNonHelloReplies() {
    Link link;
    auto *offerer = link.sessions[0]->impl.get();
    auto *answerer = link.sessions[1]->impl.get();
    link.sessions[0]->publishDescription("offer");
    const std::string offererGen(32, 'a');
    const std::string peerOne(32, 'b');
    const std::string peerTwo(32, 'c');

    // Seed initial peer generation and reset rate-limit window.
    {
        auto hello = answerer->makePacket(MessageType::Hello, {}, offererGen);
        offerer->handlePacket(hello.data(), hello.size());
        std::lock_guard lock(offerer->stateMutex);
        offerer->nextSnapshot = {};
    }

    std::atomic_int replyHellos{0};
    std::atomic_int replyDescriptions{0};
    link.setDrop([&](int side, MessageType type) {
        if (side == 0 && type == MessageType::Hello) ++replyHellos;
        if (side == 0 && type == MessageType::Description) ++replyDescriptions;
        return true;
    });

    for (int i = 0; i < 10; ++i) {
        const auto &gen = (i % 2 == 0) ? peerTwo : peerOne;
        const auto savedGen = answerer->localGeneration;
        answerer->localGeneration.assign(gen);
        auto packet = answerer->makePacket(MessageType::Hello, {}, offererGen);
        answerer->localGeneration = savedGen;
        offerer->handlePacket(packet.data(), packet.size());
    }
    link.setDrop({});

    require(replyHellos == 0, "answerer generation change solicited another Hello broadcast loop");
    // One reply snapshot sends 2 UDP copies over IPv4 broadcast.
    require(replyDescriptions > 0 && replyDescriptions <= 4,
            "answerer generation churn bypassed snapshot rate limiting");
}

static void recoveryWakeDestructionReleasesPendingLease() {
    wakeAcquires = wakeReleases = 0;
    {
        RecoveryWakeLease lease(testAcquireWake, testReleaseWake);
        lease.restart(1, true, [] { return true; });
    }
    require(wakeAcquires == 1 && wakeReleases == 1, "destruction leaked recovery lease");
}

static void concurrentTeardownWaitsForDiscoveryJoinBeforeAgentDestroy() {
    struct FakeSession {
        LocalICESignalSlot<FakeSession> &slot;
        std::atomic_bool stopEntered{false};
        std::atomic_bool allowWorkerExit{false};
        std::atomic_bool callbackSawClearedSlot{false};
        std::atomic_bool workerJoined{false};
        std::atomic_bool multicastReleased{false};
        std::atomic_bool stopping{false};
        std::jthread worker;

        explicit FakeSession(LocalICESignalSlot<FakeSession> &owner) : slot(owner) {
            worker = std::jthread([this] {
                stopEntered.wait(false);
                // Discovery callbacks call current() while stop() is joining.
                // This must not deadlock against lifecycleMutex.
                callbackSawClearedSlot.store(slot.current() == nullptr,
                                             std::memory_order_release);
                allowWorkerExit.wait(false);
            });
        }
        ~FakeSession() { stop(); }
        void stop() {
            if (stopping.exchange(true)) return;
            stopEntered.store(true, std::memory_order_release);
            stopEntered.notify_all();
            if (worker.joinable()) worker.join();
            workerJoined.store(true, std::memory_order_release);
            multicastReleased.store(true, std::memory_order_release);
        }
    };

    LocalICESignalSlot<FakeSession> slot;
    auto session = std::make_shared<FakeSession>(slot);
    slot.replace(session);

    std::atomic_bool ownerEnteredCancel{false};
    std::atomic_bool destroyedBeforeJoin{false};
    std::atomic_bool ownerDone{false};

    // Simulate endConnection() starting stop()/join() concurrently while
    // failed initAgent() in newConnection() also runs cancel() before destroy.
    std::jthread endConnectionThread([&] { slot.cancel(); });
    session->stopEntered.wait(false);

    std::jthread failedInitOwner([&] {
        ownerEnteredCancel.store(true, std::memory_order_release);
        ownerEnteredCancel.notify_all();
        slot.cancel();
        if (!session->workerJoined.load(std::memory_order_acquire) ||
            !session->multicastReleased.load(std::memory_order_acquire))
            destroyedBeforeJoin.store(true, std::memory_order_release);
        ownerDone.store(true, std::memory_order_release);
    });

    ownerEnteredCancel.wait(false);
    // Give failedInitOwner a moment to reach lifecycleMutex; it must stay
    // blocked until endConnectionThread finishes joining worker.
    std::this_thread::sleep_for(std::chrono::milliseconds(30));
if (ownerDone.load(std::memory_order_acquire)) {
        session->allowWorkerExit.store(true, std::memory_order_release);
        session->allowWorkerExit.notify_all();
        throw std::runtime_error("failed initAgent teardown returned from cancelLocalSignal before discovery joined");
    }

    session->allowWorkerExit.store(true, std::memory_order_release);
    session->allowWorkerExit.notify_all();
    endConnectionThread.join();
    failedInitOwner.join();

    require(session->callbackSawClearedSlot.load(std::memory_order_acquire),
            "discovery callback did not observe cleared slot without deadlocking");
    require(!destroyedBeforeJoin.load(std::memory_order_acquire),
            "agent destruction proceeded before discovery join and multicast release");
    require(session->workerJoined.load(std::memory_order_acquire) &&
                session->multicastReleased.load(std::memory_order_acquire),
            "discovery thread or multicast lease was not cleaned up");

    // Cancellation before initAgent() installs discovery: a late-installed
    // session is still stopped and joined when failed/cancelled init cleans up.
    slot.cancel();
    auto lateSession = std::make_shared<FakeSession>(slot);
    lateSession->allowWorkerExit.store(true, std::memory_order_release);
    slot.replace(lateSession);
    slot.cancel();
    require(lateSession->workerJoined.load(std::memory_order_acquire) &&
                lateSession->multicastReleased.load(std::memory_order_acquire) &&
                slot.current() == nullptr,
            "session installed after early endConnection() was not stopped and joined");
}

int main() {
    const std::pair<const char *, std::function<void()>> tests[] = {
        {"lost offer after peer authentication", [] { recoverLostDescription(0); }},
        {"lost answer after peer authentication", [] { recoverLostDescription(1); }},
        {"connected peer repairs lost snapshot", recoverSnapshotFromConnectedPeer},
        {"both connected stop broadcasts", noTrafficAfterBothConnected},
        {"connected peer drops multicast lock but stays reachable", connectedPeerDropsMulticastLockButStaysReachable},
        {"connected route is confirmed and followed", connectedRouteIsConfirmedAndFollowed},
        {"multicast lock follows concurrent route changes", multicastLockFollowsConcurrentRouteChanges},
        {"Rendezvous winner remains authoritative", [] { rendezvousWinnerIsPreserved(); }},
        {"late Hello cannot start a connected reply loop", [] { lateHelloDoesNotStartAReplyLoop(); }},
        {"existing Rendezvous connection is not renegotiated", [] { lateHelloDoesNotStartAReplyLoop(true); }},
        {"pending candidates remain bounded under retries", candidateRetriesDoNotAccumulateBeforeDescription},
        {"unauthenticated and stale-echo descriptions rejected", invalidDescriptionsAreRejected},
        {"connected promotion probes work in both directions", connectedPromotionProbesStillReachOfferer},
        {"IPv4 discovery carries IPv6 candidates", [] { exchangeIPv6Candidate(true, false); }},
        {"IPv6-only discovery exchanges authenticated signaling", [] { exchangeIPv6Candidate(false, true); }},
        {"dual-stack discovery works when IPv4 broadcast is lost", [] { exchangeIPv6Candidate(true, true, true); }},
        {"simultaneous IPv4 and IPv6 discovery stays connected", [] { exchangeIPv6Candidate(true, true); }},
        {"dual-stack discovery preserves Rendezvous winner", [] { rendezvousWinnerIsPreserved(true); }},
        {"IPv6 memberships retry and deduplicate interface addresses", multicastMembershipRetryAndDeduplication},
        {"IPv4 replacement offer recovers without LAN history", [] { replacementOfferWithoutLanHistory(true, false); }},
        {"IPv6 replacement offer recovers without LAN history", [] { replacementOfferWithoutLanHistory(false, true); }},
        {"dual-stack replacement offer recovers without LAN history", [] { replacementOfferWithoutLanHistory(true, true); }},
        {"first LAN contact preserves accepted ICE credentials", firstLanContactPreservesAcceptedCredentials},
        {"replacement requires authenticated complete credentials", replacementOffersRequireAuthenticatedCompleteCredentials},
        {"changed answer leaves offerer stable", changedAnswerDoesNotRestartOfferer},
        {"duplicate and post-gathering candidates are ignored", duplicateAndPostGatheringCandidatesAreIgnored},
        {"answerer generation churn uses rate-limited non-Hello replies", answererGenerationChurnUsesRateLimitedNonHelloReplies},
        {"generation watch retries past long outages with bounded backoff", generationWatchRetriesPastLongOutages},
        {"generation watch cancellation stops retries", generationWatchCancellationStopsRetries},
        {"empty replies do not finish pending candidates", emptyRepliesDoNotFinishPendingCandidates},
        {"candidate reader cancels and rejects stale responses", candidateReaderStopsOnCancellationAndStaleResponse},
        {"connected reader preserves queued candidates and legacy completion", connectedCandidateReaderPreservesLegacyCompletion},
        {"candidate reader HTTP failures return for recovery", candidateReaderErrorsRemainBounded},
        {"candidate bodies are bounded before ICE parsing", candidateBodiesAreBoundedBeforeIceParsing},
        {"late candidate rejection preserves an established transport", lateCandidateRejectionCannotReplaceConnectedTransport},
        {"recovery wake spans replacement without retry renewal", recoveryWakeSpansReplacementWithoutRetryRenewal},
        {"recovery wake rejects stale and unprotected requests", recoveryWakeRejectsStaleAndUnprotectedRequests},
        {"recovery wake destruction releases pending lease", recoveryWakeDestructionReleasesPendingLease},
        {"concurrent teardown waits for discovery join before agent destroy", concurrentTeardownWaitsForDiscoveryJoinBeforeAgentDestroy},
    };
    int failures = 0;
    for (const auto &[name, test] : tests) {
        try {
            test();
            std::printf("PASS %s\n", name);
        } catch (const std::exception &error) {
            ++failures;
            std::printf("FAIL %s: %s\n", name, error.what());
        }
    }
    return failures ? 1 : 0;
}
