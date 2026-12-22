import { useState } from "react";
import { Button, Form, Input, message } from "antd";
import {
  ArrowRightOutlined,
  EyeInvisibleOutlined,
  EyeTwoTone,
  ThunderboltFilled,
} from "@ant-design/icons";
import { Link, useNavigate } from "react-router-dom";

import { register } from "../api/authApi";
import styles from "./RegisterPage.module.css";

type RegisterFormValues = {
  firstName: string;
  lastName?: string;
  email: string;
  password: string;
};

/**
 * Registration page. Joins first/last name into a display name, then creates
 * the account; a successful response stores the token and routes to the
 * workspace.
 */
function RegisterPage() {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);

  const onFinish = async (values: RegisterFormValues) => {
    try {
      setLoading(true);

      const displayName = values.lastName
        ? `${values.firstName} ${values.lastName}`
        : values.firstName;

      const res = await register({
        displayName,
        email: values.email,
        password: values.password,
      });

      console.log("register response:", res);

      if (res?.accessToken) {
        localStorage.setItem("accessToken", res.accessToken);
      }

      message.success("Register successfully");
      navigate("/workspace");
    } catch (error) {
      console.error("register failed:", error);
      message.error("Register failed. Please try again.");
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className={styles.registerPage}>
      <section className={styles.leftPanel}>
        <div className={styles.logoBox}>
          <div className={styles.logoIcon}>
            <ThunderboltFilled />
          </div>
          <span className={styles.logoText}>LiteTask AI</span>
        </div>

        <div className={styles.leftContent}>
          <h1>
            Lightweight
            <br />
            task management
            <br />
            for agile teams.
          </h1>

          <p>
            Create, assign, and track tasks with built-in AI assistance — all
            hosted locally for maximum privacy.
          </p>

          <div className={styles.tagList}>
            <span>Kanban & List views</span>
            <span>AI Task Assistant</span>
            <span>Team Collaboration</span>
            <span>Activity History</span>
            <span>Local LLM</span>
          </div>
        </div>
      </section>

      <section className={styles.rightPanel}>
        <div className={styles.formCard}>
          <h2>Create your account</h2>
          <p className={styles.subtitle}>
            Start managing tasks with AI assistance.
          </p>

          <Form layout="vertical" onFinish={onFinish} requiredMark={false}>
            <div className={styles.nameRow}>
              <Form.Item
                label="FIRST NAME *"
                name="firstName"
                rules={[
                  { required: true, message: "Please enter your first name" },
                ]}
              >
                <Input placeholder="Alex" className={styles.input} />
              </Form.Item>

              <Form.Item label="LAST NAME" name="lastName">
                <Input placeholder="Johnson" className={styles.input} />
              </Form.Item>
            </div>

            <Form.Item
              label="EMAIL *"
              name="email"
              rules={[
                { required: true, message: "Please enter your email" },
                { type: "email", message: "Please enter a valid email" },
              ]}
            >
              <Input placeholder="alex@company.com" className={styles.input} />
            </Form.Item>

            <Form.Item
              label="PASSWORD *"
              name="password"
              rules={[
                { required: true, message: "Please enter your password" },
                { min: 8, message: "Password must be at least 8 characters" },
              ]}
            >
              <Input.Password
                placeholder="••••••••"
                className={styles.input}
                iconRender={(visible) =>
                  visible ? <EyeTwoTone /> : <EyeInvisibleOutlined />
                }
              />
            </Form.Item>

            <Button
              type="primary"
              htmlType="submit"
              block
              loading={loading}
              className={styles.createButton}
            >
              Create account <ArrowRightOutlined />
            </Button>
          </Form>

          <div className={styles.signinText}>
            Already have an account? <Link to="/login">Sign in</Link>
          </div>
        </div>
      </section>
    </div>
  );
}

export default RegisterPage;
