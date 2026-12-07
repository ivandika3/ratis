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

import importlib.util
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET


class VerifyResultsTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("verify_results", Path(__file__).with_name("verify-results.py"))
        self.module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.module)
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.reports = Path(self.directory.name)

    def report(self, method, child="", classname="org.apache.ratis.robustness.TestRegisterWithGrpc"):
        self.reports.joinpath("TEST-" + classname + ".xml").write_text(
            '<testsuite><testcase classname="' + classname + '" name="'
            + method + '">' + child + '</testcase></testsuite>')

    def test_empty_or_skipped_campaign_cannot_pass(self):
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, True)
        self.report("testCampaign(int, Type, boolean)[1]", "<skipped/>")
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, True)

    def test_other_method_cannot_satisfy_stress(self):
        self.report("testRegisters(Type, boolean, int)[1]")
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, True)

    def test_partially_skipped_campaign_cannot_pass(self):
        self.report("testCampaign(int, Type, boolean)[1]")
        path = self.reports / "TEST-org.apache.ratis.robustness.TestRegisterWithGrpc.xml"
        tree = ET.parse(path)
        skipped = ET.SubElement(tree.getroot(), "testcase", {
            "classname": "org.apache.ratis.robustness.TestRegisterWithGrpc",
            "name": "testCampaign(int, Type, boolean)[2]"})
        ET.SubElement(skipped, "skipped")
        tree.write(path)
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, True)

    def test_executed_campaign_passes_but_failure_does_not(self):
        self.report("testCampaign(int, Type, boolean)[1]")
        self.module.verify(self.reports, True)
        self.report("testCampaign(int, Type, boolean)[1]", "<failure/>")
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, True)

    def test_register_alone_cannot_satisfy_bounded_suite(self):
        self.report("testRegisters(Type, boolean, int)[1]")
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, False)

    def test_bounded_suite_requires_campaign_and_concurrent_registers(self):
        for name in ("TestClientHistory", "TestLinearizabilityChecker",
                     "TestGrpcFaultInjection", "TestRobustnessWithProcesses"):
            self.report("testExample", classname="org.apache.ratis.robustness." + name)
        for name in ("TestRegisterStateMachine", "TestRegisterSnapshots"):
            self.report("testExample", classname="org.apache.ratis.examples.register." + name)
        self.report("testExample", classname="org.apache.ratis.grpc.TestRobustnessWithGrpc")
        for method in ("testRegisters(Type, boolean, int)[1]", "testCampaign(int, Type, boolean)[1]"):
            self.report(method)
            with self.assertRaises(ValueError):
                self.module.verify(self.reports, False)

    def test_bounded_suite_requires_example_register_tests(self):
        for name in ("TestClientHistory", "TestLinearizabilityChecker",
                     "TestGrpcFaultInjection", "TestRobustnessWithProcesses"):
            self.report("testExample", classname="org.apache.ratis.robustness." + name)
        self.report("testExample", classname="org.apache.ratis.grpc.TestRobustnessWithGrpc")
        classname = "org.apache.ratis.robustness.TestRegisterWithGrpc"
        suite = ET.Element("testsuite")
        for method in ("testRegisters", "testCampaign"):
            ET.SubElement(suite, "testcase", {"classname": classname, "name": method})
        ET.ElementTree(suite).write(self.reports / ("TEST-" + classname + ".xml"))
        for name in ("TestRegisterStateMachine", "TestRegisterSnapshots"):
            with self.assertRaises(ValueError):
                self.module.verify(self.reports, False)
            self.report("testExample", classname="org.apache.ratis.examples.register." + name)
        self.module.verify(self.reports, False)
        self.report("testExample", "<skipped/>", "org.apache.ratis.examples.register.TestRegisterSnapshots")
        with self.assertRaises(ValueError):
            self.module.verify(self.reports, False)


if __name__ == "__main__":
    unittest.main()
