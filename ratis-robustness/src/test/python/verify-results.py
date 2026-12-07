#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Fail a robustness run that did not actually execute its designated Java suites."""

import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def verify(directory, stress):
    required = {"org.apache.ratis.robustness.TestRegisterWithGrpc":
                ("testCampaign",) if stress else ("testRegisters", "testCampaign")}
    if not stress:
        required.update({"org.apache.ratis.robustness." + name: ("",) for name in (
            "TestClientHistory", "TestLinearizabilityChecker",
            "TestGrpcFaultInjection", "TestRobustnessWithProcesses")})
        required.update({"org.apache.ratis.examples.register." + name: ("",) for name in (
            "TestRegisterStateMachine", "TestRegisterSnapshots")})
        required["org.apache.ratis.grpc.TestRobustnessWithGrpc"] = ("",)
    for classname, methods in required.items():
        path = directory / ("TEST-" + classname + ".xml")
        if not path.is_file():
            raise ValueError("Required robustness test report is missing: " + str(path))
        suite = [case for case in ET.parse(path).getroot().iter("testcase") if case.get("classname") == classname]
        for method in methods:
            cases = [case for case in suite if case.get("name", "").startswith(method)]
            if not cases or any(case.find(status) is not None for case in cases
                                for status in ("skipped", "failure", "error")):
                raise ValueError("Required robustness tests did not execute successfully: " + classname + "#" + method)
            print("Verified " + str(len(cases)) + " executed cases: " + classname + "#" + method)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports", type=Path, default=Path("target/robustness/surefire-reports"))
    parser.add_argument("--mode", choices=("bounded", "stress"), default="bounded")
    args = parser.parse_args()
    try:
        verify(args.reports, args.mode == "stress")
    except (ValueError, OSError, ET.ParseError) as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
