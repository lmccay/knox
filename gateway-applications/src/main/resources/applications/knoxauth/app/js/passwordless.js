/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

var passwordlessPageSuffix = "/knoxauth/passwordless.html";
var magicLinkURLBase = "/passwordless/api/v1/magiclink";

var pwKeypressed = function(event) {
    if (event.keyCode === 13) {
        requestMagicLink();
    }
};

/*
 * The service answers identically whether or not the address is known, so that this page
 * cannot be used to discover which addresses exist. This confirmation panel therefore says
 * the same thing in every case -- including when the address was never eligible -- and the
 * wording deliberately does not assert that a message was actually sent.
 */
var showConfirmation = function() {
    $('#pw-form-fieldset').hide();
    $('#pw-errorBox').hide();
    $('#pw-confirmation').show();
};

var showError = function(message) {
    $('#pw-errorBox .errorMsg').text(message);
    $('#pw-errorBox').show();
    $('#pw-sendLoading').css('visibility', 'hidden');
    $('#pw-send').removeAttr('disabled');
};

var requestMagicLink = function() {
    var email = document.getElementById('email').value;
    if (!email || email.trim().length === 0) {
        showError("Please enter your email address.");
        return;
    }

    $('#pw-sendLoading').css('visibility', 'visible');
    $('#pw-send').attr('disabled', 'disabled');
    $('#pw-errorBox').hide();

    var pathname = window.location.pathname;
    var topologyContext = pathname.replace(passwordlessPageSuffix, "");
    var requestUrl = topologyContext + magicLinkURLBase;

    var request = ((window.XMLHttpRequest) ? new XMLHttpRequest() : new ActiveXObject("Microsoft.XMLHTTP"));
    request.open("POST", requestUrl, true);
    request.setRequestHeader("Content-Type", "application/x-www-form-urlencoded");
    request.send("email=" + encodeURIComponent(email.trim()));

    request.onreadystatechange = function() {
        if (request.readyState === 4) {
            // 202 is the expected answer for every outcome. 200/204 are tolerated so that a
            // proxy normalising the status code does not turn a success into a visible error.
            if (request.status === 202 || request.status === 200 || request.status === 204) {
                showConfirmation();
            } else if (request.status === 429) {
                showError("Too many requests. Please wait a few minutes and try again.");
            } else {
                // No detail from the response body: it would be attacker-controlled text, and
                // the body carries nothing actionable anyway.
                showError("Unable to process the request right now. Please try again later.");
            }
        }
    };
};
