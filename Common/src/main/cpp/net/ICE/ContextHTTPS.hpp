/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2, Libre 3, Dexcom G7/ONE+,              */
/*      Sibionics GS1Sb and Accu-Chek SmartGuide sensors.                            */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Nov 21 11:08:14 CET 2025                                                 */
#pragma once 
#include <atomic>
#include <memory>
#include <vector>
#include <string_view>
#include <span>
#include <string>
#include <openssl/ssl.h>

using namespace std::literals;

struct HTTPSRequestOptions {
    int timeoutMilliseconds = 15000;
    // When positive, replaces the deadline once the request has been sent, so
    // a server that holds a long-poll is not abandoned mid-wait.
    int responseTimeoutMilliseconds = 0;
    std::shared_ptr<const std::atomic_bool> cancelled;
    // A second, independent stop signal, e.g. a rendezvous server whose
    // attempt lost to another server while the negotiation itself goes on.
    std::shared_ptr<const std::atomic_bool> superseded;
    bool verifyCertificate = true;
    // Optional: receives the Location header of the final response. Redirects
    // are never followed here; that is the caller's decision.
    std::string *location = nullptr;
    // Optional TLS client identity, installed on this one connection only.
    const struct HttpsClientIdentity *client = nullptr;
    // Optional output for distinguishing connection/write failure from a
    // request whose response may have been held by the server.
    bool *requestSent = nullptr;
};

// Borrowed only for one connection. Never installed on the shared SSL_CTX.
struct HttpsClientIdentity {
    X509 *certificate;
    EVP_PKEY *privateKey;
    X509 *issuer;
};

class ContextHTTPS {
friend class TurnStreamRelay;
private:
    SSL_CTX* ctx=nullptr;
    bool error=false;
static bool initLibrary();
public:

    static ContextHTTPS &getContext() ;
    ContextHTTPS();
    ~ContextHTTPS();
std::pair<std::vector<char>,int> request(const std::string_view host,int port,const std::string_view path,const std::string_view TYPE,const std::span<const char> input, const std::string_view header={}, const HTTPSRequestOptions &options={});
std::pair<std::vector<char>,int>   getRequest(const std::string_view host,int port,const std::string_view path,const std::span<const char> input={}, const std::string_view header={}, const HTTPSRequestOptions &options={})  {
    return  request(host, port,path,"GET"sv, input,header,options) ;
    }
std::pair<std::vector<char>,int>  putRequest(const std::string_view host,int port,const std::string_view path,const std::span<const char> input={}, const std::string_view header={}, const HTTPSRequestOptions &options={})  {
    return  request(host, port,path,"PUT"sv, input,header,options) ;
    }
std::pair<std::vector<char>,int>  postRequest(const std::string_view host,int port,const std::string_view path,const std::span<const char> input={}, const std::string_view header={}, const HTTPSRequestOptions &options={})  {
    return  request(host, port,path,"POST"sv, input,header,options) ;
    }
 };
