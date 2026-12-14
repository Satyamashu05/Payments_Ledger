pipeline {
    agent any

    options {
        skipDefaultCheckout(true)
        timestamps()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    triggers {
        githubPush()
        pollSCM('H/5 * * * *')
    }

    // Local-registry switch for a demo without internet: the image skips Docker Hub, goes straight
    // into minikube's node and is deployed from there. Needs "make preload" done beforehand (base
    // images, cluster images and the Trivy database all cached locally).
    parameters {
        booleanParam(name: 'LOCAL_IMAGES', defaultValue: false,
                     description: 'No internet: skip Docker Hub, load the image into minikube and deploy it from there')
        string(name: 'MINIKUBE_PROFILE', defaultValue: 'minikube', description: 'minikube profile to load images into')
    }
    
    stages {
        stage('Checkout') {
            steps {
                checkout scm
                script {
                    env.IMAGE_TAG = sh(script: 'git rev-parse --short=7 HEAD', returnStdout: true).trim()
                }
                echo "Building commit ${env.IMAGE_TAG}"
            }
        }

        stage('Build') {
            steps {
                dir('app') {
                    sh './mvnw -B -q compile'
                }
            }
        }

        // Unit tests, Testcontainers integration tests (real Postgres) and concurrency tests.
        stage('Tests') {
            steps {
                dir('app') {
                    sh './mvnw -B test'
                }
            }
            post {
                always {
                    junit allowEmptyResults: true, testResults: 'app/target/surefire-reports/*.xml'
                }
            }
        }

        stage('Docker build') {
            steps {
                sh 'docker build -t payments-ledger:$IMAGE_TAG app'
            }
        }

        // Scan the image before it leaves this machine. Fails the build on any CRITICAL
        // vulnerability that has a fix available. Trivy is pinned to 0.69.3 by digest:
        // 0.69.4-0.69.6 and "latest" were compromised in a supply-chain attack (March 2026).
        stage('Trivy scan') {
            environment {
                TRIVY = 'aquasec/trivy:0.69.3@sha256:bcc376de8d77cfe086a917230e818dc9f8528e3c852f7b1aff648949b6258d1c'
            }
            steps {
                sh '''
                    OFFLINE_FLAGS=""
                    if [ "$LOCAL_IMAGES" = "true" ]; then OFFLINE_FLAGS="--skip-db-update --skip-java-db-update --offline-scan"; fi
                    TRIVY_RUN="docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v trivy-cache:/root/.cache $TRIVY image --quiet --ignore-unfixed $OFFLINE_FLAGS"
                    echo "--- Report: HIGH and CRITICAL (for information) ---"
                    $TRIVY_RUN --severity HIGH,CRITICAL --exit-code 0 payments-ledger:$IMAGE_TAG
                    echo "--- Gate: fail on CRITICAL ---"
                    $TRIVY_RUN --severity CRITICAL --exit-code 1 payments-ledger:$IMAGE_TAG
                '''
            }
        }

        // The Docker Hub token is read from Vault for this build only. Jenkins itself holds just
        // the AppRole login ("vault-approle": role id + secret id), never the Docker Hub token.
        stage('Push to Docker Hub') {
            when { expression { !params.LOCAL_IMAGES } }
            steps {
                withCredentials([usernamePassword(credentialsId: 'vault-approle',
                                                  usernameVariable: 'VAULT_ROLE_ID',
                                                  passwordVariable: 'VAULT_SECRET_ID')]) {
                    script {
                        env.DOCKER_USER = sh(script: 'scripts/vault-get.sh dockerhub username', returnStdout: true).trim()
                    }
                    sh '''
                        scripts/vault-get.sh dockerhub token | docker login -u "$DOCKER_USER" --password-stdin
                        docker tag payments-ledger:$IMAGE_TAG $DOCKER_USER/payments-ledger:$IMAGE_TAG
                        docker push $DOCKER_USER/payments-ledger:$IMAGE_TAG
                    '''
                }
            }
        }

        stage('Load image into minikube') {
            when { expression { params.LOCAL_IMAGES } }
            steps {
                sh 'minikube -p "$MINIKUBE_PROFILE" image load payments-ledger:$IMAGE_TAG'
                script { env.APP_IMAGE = 'payments-ledger' }
            }
        }

        stage('Deploy with Ansible') {
            steps {
                script {
                    if (!params.LOCAL_IMAGES) { env.APP_IMAGE = "${env.DOCKER_USER}/payments-ledger" }
                }
                sh '''
                    ansible-playbook -i ansible/inventory.ini ansible/deploy.yml \
                      -e app_image=$APP_IMAGE \
                      -e app_tag=$IMAGE_TAG
                '''
            }
        }

        // Correctness gate: 60 s of real traffic against the new version, then the reconciler is
        // asked whether that version broke any ledger rule. If it did, the Deployment is rolled
        // back to the previous version and this stage (and the build) fails. No human involved.
        stage('Release gate') {
            steps {
                sh 'scripts/release-gate.sh $IMAGE_TAG'
            }
        }
    }

    post {
        always {
            sh 'docker logout || true'
        }
        success {
            echo "Deployed ${env.IMAGE_TAG} and it passed the release gate"
        }
        failure {
            echo "Build ${env.IMAGE_TAG} failed. If the release gate failed, the previous version is running again; see the stage log for the violations to correct."
        }
    }
}